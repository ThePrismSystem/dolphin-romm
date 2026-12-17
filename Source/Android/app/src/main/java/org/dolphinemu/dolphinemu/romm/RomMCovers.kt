// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.dolphinemu.dolphinemu.model.GameFile
import org.dolphinemu.dolphinemu.romm.sync.RomMApiClient
import org.dolphinemu.dolphinemu.services.GameFileCacheManager
import org.dolphinemu.dolphinemu.utils.Log
import java.io.File

/**
 * RomM's cover art for the game grid, shown before GameTDB's. After RomM connects, every cover is
 * downloaded in the background; a cover the grid shows before its download is fetched right then.
 */
object RomMCovers {
    private const val DOWNLOADS_AT_ONCE = 6
    private val json = Json { ignoreUnknownKeys = true }
    private val indexSerializer = MapSerializer(Long.serializer(), String.serializer())
    private val refreshLock = Mutex()

    /** Cover path on the server by ROM id, for ROMs that have a cover. */
    @Volatile private var covers: Map<Long, String>? = null

    private fun directory() = File(RomMManager.rommDirectory(), "covers").apply { mkdirs() }

    private fun indexFile() = File(RomMManager.rommDirectory(), "covers.json")

    private fun index(): Map<Long, String> = covers ?: synchronized(this) {
        covers ?: runCatching { json.decodeFromString(indexSerializer, indexFile().readText()) }
            .getOrDefault(emptyMap()).also { covers = it }
    }

    fun hasIndex(): Boolean = indexFile().exists()

    /**
     * Lists RomM's covers again when [relist] is set or none were listed yet, then downloads every
     * cover that isn't on the device. Blocking; run off the main thread.
     */
    suspend fun refresh(credentials: RomMCredentials, platformIds: List<Long>, relist: Boolean) =
        refreshLock.withLock { refreshLocked(credentials, platformIds, relist) }

    private suspend fun refreshLocked(credentials: RomMCredentials, platformIds: List<Long>, relist: Boolean) {
        val api = RomMApiClient(credentials)
        val listed = if (relist || !hasIndex()) {
            runCatching { api.listCovers(platformIds) }
                .onFailure { Log.warning("[RomM] Listing covers failed: ${it.message}") }
                .getOrNull()
        } else {
            null
        }
        if (listed != null) {
            val hadCovers = index().isNotEmpty()
            covers = listed
            runCatching { indexFile().writeText(json.encodeToString(indexSerializer, listed)) }
            RomMCoverPaths.stale(directory().list()?.toSet() ?: emptySet(), listed)
                .forEach { File(directory(), it).delete() }
            // Covers the grid already drew came from GameTDB; drawing them again picks up RomM's.
            if (!hadCovers && listed.isNotEmpty()) withContext(Dispatchers.Main) { GameFileCacheManager.startRescan() }
        }
        downloadMissing(api)
    }

    private suspend fun downloadMissing(api: RomMApiClient) = coroutineScope {
        val missing = index().filter { (romId, path) -> !file(romId, path).exists() }.entries.toList()
        if (missing.isEmpty()) return@coroutineScope
        Log.info("[RomM] Downloading ${missing.size} covers")
        missing.chunked((missing.size + DOWNLOADS_AT_ONCE - 1) / DOWNLOADS_AT_ONCE).map { part ->
            async(Dispatchers.IO) { part.forEach { (romId, path) -> download(api, romId, path) } }
        }.awaitAll()
    }

    private fun file(romId: Long, path: String) = File(directory(), RomMCoverPaths.fileName(romId, path))

    private fun download(api: RomMApiClient, romId: Long, path: String): File? = runCatching {
        val target = file(romId, path)
        val partial = File.createTempFile("$romId-", ".part", directory())
        partial.writeBytes(api.downloadCover(path))
        if (!partial.renameTo(target)) partial.delete()
        target.takeIf { it.exists() }
    }.onFailure { Log.warning("[RomM] Cover for ROM $romId failed: ${it.message}") }.getOrNull()

    private fun coverPath(game: GameFile): Pair<Long, String>? {
        val romId = RomMManager.fileForPath(game.getPath())?.romId
            ?: RomMManager.linkForGameId(game.getGameId())?.romId
            ?: return null
        return index()[romId]?.let { romId to it }
    }

    /** Part of the grid's cover cache key, so a game shows RomM's cover once RomM has one. */
    fun coverKey(game: GameFile): String = coverPath(game)?.second ?: ""

    /** RomM's cover for [game], downloading it first if needed; null if RomM has none. Blocking. */
    fun coverFile(game: GameFile): File? {
        val (romId, path) = coverPath(game) ?: return null
        val file = file(romId, path)
        if (file.exists()) return file
        val credentials = RomMManager.prefs.credentials ?: return null
        return download(RomMApiClient(credentials), romId, path)
    }
}
