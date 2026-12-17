// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm

import android.content.Context
import android.net.TrafficStats
import android.os.Process
import android.util.Base64
import androidx.lifecycle.Observer
import androidx.lifecycle.asFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.dolphinemu.dolphinemu.model.GameFile
import org.dolphinemu.dolphinemu.romm.sync.RomMApiClient
import org.dolphinemu.dolphinemu.romm.sync.RomMSaveSync
import org.dolphinemu.dolphinemu.services.GameFileCacheManager
import org.dolphinemu.dolphinemu.ui.platform.PlatformTab
import org.dolphinemu.dolphinemu.utils.AfterDirectoryInitializationRunner
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization.DirectoryInitializationState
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
        data object SigningIn : Status
        data object DownloadingList : Status
        data class Connected(val gameCount: Int) : Status

        /** [signInRejected]: the server refused the session, as opposed to a later step failing. */
        data class Failed(val message: String, val signInRejected: Boolean = false) : Status
    }

    private const val PLATFORMS = """["ngc","wii"]"""
    private const val LINE_LENGTH = 64
    private const val SCAN_POLL_MS = 500L

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow<Status>(Status.NotConfigured)
    val status: StateFlow<Status> = _status

    /** Set while Dolphin's game list reads RomM games it hasn't cached; null otherwise. */
    private val _scan = MutableStateFlow<LibraryScan?>(null)
    val scan: StateFlow<LibraryScan?> = _scan

    /** The game-grid tab for each RomM library folder, from the server's platform list. */
    @Volatile private var tabsByFolder: Map<String, PlatformTab> = emptyMap()
    @Volatile private var libraryPlatformIds: List<Long> = emptyList()
    @Volatile private var cachedRomMPaths: Set<String> = emptySet()
    private var scanJob: Job? = null // main thread only

    private val engineLock = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val linksSerializer = MapSerializer(String.serializer(), RomMGameLink.serializer())

    private lateinit var appContext: Context
    @Volatile private var engineReady = false
    @Volatile private var connected = false
    @Volatile private var catalog: List<RomMFile> = emptyList()
    @Volatile private var links: Map<String, RomMGameLink> = emptyMap()
    /**
     * The stored listing is in Dolphin's user directory, which isn't set up right away (after an
     * update, Dolphin first copies its system files). Read before then, the listing came back empty
     * but counted as loaded, and the next rescan dropped every RomM game from the game list.
     */
    private val storedLibrary = LoadWhenReady(DirectoryInitialization::areDolphinDirectoriesReady, ::loadStoredLibrary)

    /** Completed once app startup has created the engine; a launcher can boot a game before that. */
    private val engineStarted = CompletableDeferred<Unit>()

    val prefs: RomMPrefs by lazy { RomMPrefs(appContext) }

    fun onApplicationCreate(context: Context) {
        appContext = context.applicationContext
        GameFileCacheManager.isRescanning().observeForever(::trackScan)
        AfterDirectoryInitializationRunner().runWithoutLifecycle {
            scope.launch {
                try {
                    ensureLibraryLoaded()
                    initializeEngine()
                } finally {
                    engineStarted.complete(Unit)
                }
                RomMSaveSync.catchUp()
                if (prefs.hasCredentials && connect() &&
                    CatalogAge.isStale(prefs.lastCatalogSync, System.currentTimeMillis())
                ) {
                    refreshLibrary()
                }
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
        cachedRomMPaths = games.map { it.getPath() }.filter(RomMPaths::isRomMPath).toSet()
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

    // The suspend functions below make blocking network calls and are called from the UI, so each
    // one moves to Dispatchers.IO itself.

    /** Signs in with new credentials, replacing any previous connection. */
    suspend fun signIn(credentials: RomMCredentials): Boolean = withContext(Dispatchers.IO) {
        prefs.credentials = credentials
        connectLocked(synchronize = true, freshSignIn = true)
    }

    suspend fun signOut() = withContext(Dispatchers.IO) {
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

    /** Connects with the stored credentials, unless already connected, and loads the library listing. */
    suspend fun connect(): Boolean = withContext(Dispatchers.IO) { connectLocked(synchronize = false) }

    /**
     * [synchronize]: download the library list even if the engine has one from an earlier session,
     * reconnecting if already connected; otherwise an existing connection is kept.
     * [freshSignIn]: credentials the server rejects are forgotten, so the sign-in form returns.
     */
    private suspend fun connectLocked(synchronize: Boolean, freshSignIn: Boolean = false): Boolean = engineLock.withLock {
        if (connected && !synchronize) return@withLock true
        val credentials = prefs.credentials
        if (credentials == null || !engineReady) {
            _status.value = Status.NotConfigured
            return@withLock false
        }

        _status.value = Status.SigningIn
        if (connected) {
            RomMNative.disconnect()
            connected = false
        }
        applyEngineSettings()

        val session = RomMNative.configureSession(
            credentials.server, credentials.username, credentials.password, credentials.allowHttp
        )
        if (session != RomMNative.OK) {
            val message = RomMNative.resultString(session)
            Log.error("[RomM] Signing in failed: $message")
            if (freshSignIn) prefs.credentials = null
            _status.value = Status.Failed(message, signInRejected = true)
            return@withLock false
        }

        startDownload()
        val result = RomMNative.connect(synchronize)
        if (result != RomMNative.OK) {
            val message = RomMNative.resultString(result)
            Log.error("[RomM] Connecting failed: $message")
            _status.value = Status.Failed(message)
            return@withLock false
        }

        connected = true
        if (synchronize) prefs.lastCatalogSync = System.currentTimeMillis()
        runCatching { RomMApiClient(credentials).listPlatforms() }
            .onSuccess {
                tabsByFolder = RomMPlatforms.tabsByFolder(it)
                libraryPlatformIds = RomMPlatforms.libraryPlatformIds(it)
            }
            .onFailure { Log.warning("[RomM] Listing platforms failed: ${it.message}") }
        refreshListing()
        markScanPending()
        _status.value = Status.Connected(catalog.size)
        requestRescan()
        scope.launch { RomMCovers.refresh(credentials, libraryPlatformIds, relist = synchronize) }
        true
    }

    /** Connects if needed; used right before booting a RomM game. */
    suspend fun ensureConnected(): Boolean {
        engineStarted.await()
        return connect()
    }

    /** Fetches the latest catalog from the server. */
    suspend fun refreshLibrary(): Boolean = withContext(Dispatchers.IO) {
        if (!connected) return@withContext connectLocked(synchronize = true)
        val refreshed = engineLock.withLock {
            startDownload()
            var outcome = RomMNative.refreshCatalog(false)
            if (outcome[0] == RomMNative.OK && outcome[1] == 0) {
                // Publication waits for open files to close; try once more with the staged copy.
                outcome = RomMNative.refreshCatalog(true)
            }
            if (outcome[0] != RomMNative.OK) {
                _status.value = Status.Failed(RomMNative.resultString(outcome[0]))
                return@withLock false
            }
            if (outcome[1] == 1) prefs.lastCatalogSync = System.currentTimeMillis()
            refreshListing()
            markScanPending()
            _status.value = Status.Connected(catalog.size)
            true
        }
        if (refreshed) {
            requestRescan()
            prefs.credentials?.let { scope.launch { RomMCovers.refresh(it, libraryPlatformIds, relist = true) } }
        }
        refreshed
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

    /**
     * Tuned for the game list reading a little of many games at once as well as for play: small
     * blocks so a header read doesn't download a whole mebibyte, one request slot per game the list
     * reads at a time (GameFileCache's VIRTUAL_GAMES_READ_AT_ONCE), read-ahead kept at 64 MiB, and
     * the whole-game download starting only once a game has been open a while, as when playing.
     */
    private fun applyEngineSettings() {
        val settings = """{"cache":{"max_size_mib":${prefs.cacheSizeMib},"block_size_mib":0.25,""" +
            """"foreground_slots":8,"background_workers":4,"read_ahead":{"maximum_blocks":256},""" +
            """"progressive":{"minimum_open_seconds":5.0,"minimum_read_calls":64}}}"""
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
    private fun ensureLibraryLoaded() = storedLibrary.ensure()

    private fun loadStoredLibrary() {
        runCatching {
            val stored = File(rommDirectory(), "catalog.json")
            if (stored.exists()) catalog = RomMCatalog.parse(stored.readText())
        }
        runCatching {
            val stored = File(rommDirectory(), "game-links.json")
            if (stored.exists()) links = json.decodeFromString(linksSerializer, stored.readText())
        }
        pushKnownSizes()
        if (prefs.hasCredentials && _status.value == Status.NotConfigured) _status.value = Status.SigningIn
    }

    /** The app's received-bytes counter when the current library download started. */
    @Volatile var downloadStartRxBytes = 0L
        private set

    private fun startDownload() {
        downloadStartRxBytes = TrafficStats.getUidRxBytes(Process.myUid())
        _status.value = Status.DownloadingList
    }

    /** Shows the game-details step as pending until the rescan requested next picks it up. */
    private fun markScanPending() {
        val counter = ScanCounter.forScan(catalog, cachedRomMPaths, tabsByFolder)
        _scan.value = if (counter.total > 0) counter.record(LongArray(0)) else null
    }

    /** Follows Dolphin's game-list rescans, counting the RomM games each one reads. */
    private fun trackScan(rescanning: Boolean) {
        scanJob?.cancel()
        scanJob = null
        if (!rescanning) return
        scanJob = scope.launch {
            try {
                // A rescan is flagged before Dolphin's directories are set up, and runs only after.
                DirectoryInitialization.getDolphinDirectoriesState().asFlow()
                    .first { it == DirectoryInitializationState.DOLPHIN_DIRECTORIES_INITIALIZED }
                ensureLibraryLoaded()
                val counter = ScanCounter.forScan(catalog, cachedRomMPaths, tabsByFolder)
                if (counter.total == 0) return@launch
                RomMNative.takeOpenedFileIds() // opens before this scan don't count
                while (isActive) {
                    _scan.value = counter.record(RomMNative.takeOpenedFileIds())
                    delay(SCAN_POLL_MS)
                }
            } finally {
                _scan.value = null
            }
        }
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
}
