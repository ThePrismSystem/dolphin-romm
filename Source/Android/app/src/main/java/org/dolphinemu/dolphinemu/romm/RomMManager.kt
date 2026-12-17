// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm

import android.content.Context
import android.util.Base64
import androidx.lifecycle.Observer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.dolphinemu.dolphinemu.model.GameFile
import org.dolphinemu.dolphinemu.romm.sync.RomMSaveSync
import org.dolphinemu.dolphinemu.services.GameFileCacheManager
import org.dolphinemu.dolphinemu.utils.AfterDirectoryInitializationRunner
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import org.dolphinemu.dolphinemu.utils.Log
import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate

/**
 * Owns the RomM-On-Demand engine and the RomM library as Dolphin sees it: which `romm://` paths
 * exist, which RomM ROM each game ID belongs to, and the connection state shown in settings.
 */
object RomMManager {
    sealed interface Status {
        data object NotConfigured : Status
        data object Connecting : Status
        data class Connected(val gameCount: Int) : Status
        data class Failed(val message: String) : Status
    }

    private const val PLATFORMS = """["ngc","wii"]"""
    private const val LINE_LENGTH = 64

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow<Status>(Status.NotConfigured)
    val status: StateFlow<Status> = _status

    private val engineLock = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val linksSerializer = MapSerializer(String.serializer(), RomMGameLink.serializer())

    private lateinit var appContext: Context
    @Volatile private var engineReady = false
    @Volatile private var connected = false
    @Volatile private var catalog: List<RomMFile> = emptyList()
    @Volatile private var links: Map<String, RomMGameLink> = emptyMap()
    private val libraryLoadLock = Any()
    @Volatile private var libraryLoaded = false

    val prefs: RomMPrefs by lazy { RomMPrefs(appContext) }

    fun onApplicationCreate(context: Context) {
        appContext = context.applicationContext
        AfterDirectoryInitializationRunner().runWithoutLifecycle {
            scope.launch {
                ensureLibraryLoaded()
                initializeEngine()
                RomMSaveSync.catchUp()
                if (prefs.credentials != null) connect()
            }
        }
    }

    fun rommDirectory(): File = File(DirectoryInitialization.getUserDirectory(), "RomM").apply { mkdirs() }

    /**
     * The `romm://` paths the game list should scan. Loads the stored listing first, so a rescan
     * that runs before RomM connects doesn't drop (and later re-stream) every RomM game.
     */
    fun gamePaths(): Array<String> {
        ensureLibraryLoaded()
        return catalog.map { it.path }.toTypedArray()
    }

    fun isConnected(): Boolean = connected

    fun fileForPath(path: String): RomMFile? {
        val id = RomMPaths.fileId(path) ?: return null
        ensureLibraryLoaded()
        return catalog.firstOrNull { it.fileId == id }
    }

    fun linkForGameId(gameId: String): RomMGameLink? {
        ensureLibraryLoaded()
        return links[gameId]
    }

    /**
     * Called with every game in the cache whenever the game list is rebuilt. Records which RomM ROM
     * each game ID belongs to and returns the games to show, without RomM copies of local games.
     */
    fun onGamesScanned(games: Array<GameFile>): Array<GameFile> {
        val infos = games.associateWith {
            GameInfo(it.getPath(), it.getGameId(), it.getRevision(), it.getDiscNumber())
        }
        val romOfFile = catalog.associate { it.fileId to it.romId }
        if (romOfFile.isNotEmpty()) {
            val updated = RomMGameList.romIdsByGameId(games.toList(), romOfFile) { infos.getValue(it) }
            if (updated != links) {
                links = updated
                runCatching {
                    File(rommDirectory(), "game-links.json").writeText(json.encodeToString(linksSerializer, updated))
                }
            }
        }
        return RomMGameList.hideRemoteDuplicates(games.toList()) { infos.getValue(it) }.toTypedArray()
    }

    /** Signs in with new credentials, replacing any previous connection. */
    suspend fun signIn(credentials: RomMCredentials): Boolean {
        prefs.credentials = credentials
        return connect()
    }

    suspend fun signOut() {
        engineLock.withLock {
            if (engineReady) {
                RomMNative.disconnect()
                RomMNative.forgetConnection()
            }
            connected = false
            prefs.credentials = null
            _status.value = Status.NotConfigured
        }
    }

    /** Connects (or reconnects) with the stored credentials and refreshes the library listing. */
    suspend fun connect(): Boolean = engineLock.withLock {
        val credentials = prefs.credentials
        if (credentials == null || !engineReady) {
            _status.value = Status.NotConfigured
            return@withLock false
        }

        _status.value = Status.Connecting
        if (connected) {
            RomMNative.disconnect()
            connected = false
        }
        applyEngineSettings()

        var result = RomMNative.configureSession(
            credentials.server, credentials.username, credentials.password, credentials.allowHttp
        )
        if (result == RomMNative.OK) result = RomMNative.connect(true)
        if (result != RomMNative.OK) {
            val message = RomMNative.resultString(result)
            Log.error("[RomM] Connecting failed: $message")
            _status.value = Status.Failed(message)
            return@withLock false
        }

        connected = true
        refreshListing()
        _status.value = Status.Connected(catalog.size)
        requestRescan()
        true
    }

    /** Connects if needed; used right before booting a RomM game. */
    suspend fun ensureConnected(): Boolean = connected || connect()

    /** Fetches the latest catalog from the server. */
    suspend fun refreshLibrary(): Boolean {
        if (!connected) return connect()
        engineLock.withLock {
            var outcome = RomMNative.refreshCatalog(false)
            if (outcome[0] == RomMNative.OK && outcome[1] == 0) {
                // Publication waits for open files to close; try once more with the staged copy.
                outcome = RomMNative.refreshCatalog(true)
            }
            if (outcome[0] != RomMNative.OK) {
                _status.value = Status.Failed(RomMNative.resultString(outcome[0]))
                return false
            }
            refreshListing()
            _status.value = Status.Connected(catalog.size)
        }
        requestRescan()
        return true
    }

    /** Returns the protocol probe status, or a negative result code on failure. */
    fun probe(server: String): Int {
        val (result, status) = RomMNative.probeProtocol(server).let { it[0] to it[1] }
        return if (result == RomMNative.OK) status else -result
    }

    fun engineStats(): String? = if (connected) RomMNative.stats() else null

    private fun initializeEngine() {
        if (engineReady) return
        val stateDir = File(rommDirectory(), "engine").apply { mkdirs() }
        val result = RomMNative.initialize(stateDir.path, PLATFORMS)
        if (result != RomMNative.OK) {
            Log.error("[RomM] Engine creation failed: ${RomMNative.resultString(result)}")
            _status.value = Status.Failed(RomMNative.resultString(result))
            return
        }
        val caResult = RomMNative.setCaBundle(trustedCertificatesPem())
        if (caResult != RomMNative.OK) Log.error("[RomM] CA bundle rejected: ${RomMNative.resultString(caResult)}")
        engineReady = true
        pushKnownSizes()
    }

    private fun applyEngineSettings() {
        val settings = """{"cache":{"max_size_mib":${prefs.cacheSizeMib}}}"""
        val result = RomMNative.setSettings(settings)
        if (result != RomMNative.OK) Log.warning("[RomM] Settings rejected: ${RomMNative.resultString(result)}")
    }

    private fun refreshListing() {
        val listing = RomMNative.listFiles() ?: return
        val files = runCatching { RomMCatalog.playable(RomMCatalog.parse(listing)) }
            .onFailure { Log.error("[RomM] Unreadable catalog listing: ${it.message}") }
            .getOrNull() ?: return
        catalog = files
        runCatching { File(rommDirectory(), "catalog.json").writeText(RomMCatalog.encode(files)) }
        pushKnownSizes()
    }

    private fun pushKnownSizes() {
        val files = catalog
        RomMNative.setKnownFiles(
            files.map { it.path }.toTypedArray(),
            files.map { it.sizeBytes }.toLongArray(),
        )
    }

    /** The last listing and game links, so RomM games stay listed while offline. */
    private fun ensureLibraryLoaded() {
        if (libraryLoaded) return
        synchronized(libraryLoadLock) { loadStoredLibrary() }
    }

    private fun loadStoredLibrary() {
        if (libraryLoaded) return
        libraryLoaded = true
        runCatching {
            val stored = File(rommDirectory(), "catalog.json")
            if (stored.exists()) catalog = RomMCatalog.parse(stored.readText())
        }
        runCatching {
            val stored = File(rommDirectory(), "game-links.json")
            if (stored.exists()) links = json.decodeFromString(linksSerializer, stored.readText())
        }
        pushKnownSizes()
        if (prefs.credentials != null && _status.value == Status.NotConfigured) _status.value = Status.Connecting
    }

    /** Rescans the game list, waiting for a rescan already in progress to finish first. */
    private suspend fun requestRescan() = withContext(Dispatchers.Main) {
        val rescanning = GameFileCacheManager.isRescanning()
        if (rescanning.value != true) {
            GameFileCacheManager.startRescan()
            return@withContext
        }
        rescanning.observeForever(object : Observer<Boolean> {
            override fun onChanged(value: Boolean) {
                if (!value) {
                    rescanning.removeObserver(this)
                    GameFileCacheManager.startRescan()
                }
            }
        })
    }

    /** System and user-installed CA certificates as PEM, for the engine's TLS verification. */
    private fun trustedCertificatesPem(): String {
        val store = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        val pem = StringBuilder()
        for (alias in store.aliases()) {
            val certificate = store.getCertificate(alias) as? X509Certificate ?: continue
            val body = Base64.encodeToString(certificate.encoded, Base64.NO_WRAP)
            pem.append("-----BEGIN CERTIFICATE-----\n")
            body.chunked(LINE_LENGTH).forEach { pem.append(it).append('\n') }
            pem.append("-----END CERTIFICATE-----\n")
        }
        return pem.toString()
    }

    /** Normalizes what the user typed into a base URL; a bare host becomes https://. */
    fun normalizeServer(input: String): String {
        val trimmed = input.trim().trimEnd('/')
        return if (trimmed.contains("://")) trimmed else "https://$trimmed"
    }
}
