// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm

import android.content.Context
import io.github.theprismsystem.romm.RomMCovers
import io.github.theprismsystem.romm.RomMManager
import io.github.theprismsystem.romm.RomMPaths
import io.github.theprismsystem.romm.sync.RomMSaveSync
import org.dolphinemu.dolphinemu.model.GameFile
import org.dolphinemu.dolphinemu.romm.sync.DolphinSaveAdapter
import org.dolphinemu.dolphinemu.romm.sync.SyncStateMigration
import org.dolphinemu.dolphinemu.services.GameFileCacheManager
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Dolphin's game list and covers on top of the RomM kit. */
object DolphinRomMLibrary {
    /** RomM's names by path, kept until the game list is rebuilt. */
    private val names = ConcurrentHashMap<String, String>()

    @Volatile private var firstDiscs: Map<Long, Long> = emptyMap()

    fun initialize(context: Context) {
        RomMSaveSync.install(DolphinSaveAdapter)
        val catchUp = RomMManager.onEngineStarted
        // Saves waiting to upload were stored by game ID before the kit; convert them before reading.
        RomMManager.onEngineStarted = {
            SyncStateMigration.migrateFile(File(RomMManager.rommDirectory(), "sync-state.json"))
            catchUp()
        }
        RomMManager.initialize(context, DolphinRomMHost)
        GameFileCacheManager.isRescanning().observeForever { rescanning ->
            if (rescanning) RomMManager.onScanStarted() else RomMManager.onScanFinished()
        }
    }

    /** The `romm://` paths the game list should scan. */
    fun gamePaths(): Array<String> = RomMManager.gamePaths().toTypedArray()

    /**
     * Called with every game in the cache whenever the game list is rebuilt. Records which RomM ROM
     * each game ID belongs to and returns the games to show, without RomM copies of local games.
     */
    fun onGamesScanned(games: Array<GameFile>): Array<GameFile> {
        names.clear()
        val infos = games.associateWith { GameInfo(it.getPath(), it.getGameId(), it.getRevision(), it.getDiscNumber()) }
        val all = games.toList()
        val romIds = RomMManager.romIdsByFileId()
        firstDiscs = DolphinRomMRules.firstDiscs(all, romIds) { infos.getValue(it) }
        RomMManager.onGamesScanned(
            all.map { it.getPath() }.filter(RomMPaths::isRomMPath).toSet(),
            DolphinRomMRules.links(all, romIds) { infos.getValue(it) },
        )
        return DolphinRomMRules.visibleGames(all, romIds) { infos.getValue(it) }.toTypedArray()
    }

    /** RomM's name for the game at [path]; null for games that don't come from RomM. */
    fun nameOf(path: String): String? =
        names[path] ?: RomMManager.fileForPath(path)?.let(DolphinRomMRules::name)?.also { names[path] = it }

    /** The ROM whose saves a game uses: that of its first disc, or null for its own. */
    fun savesOf(game: GameFile, romId: Long): Long? =
        if (game.getDiscNumber() == 0) null else firstDiscs[romId] ?: RomMManager.linkForKey(game.getGameId())?.romId

    private fun romIdOf(game: GameFile): Long? = RomMManager.romIdFor(game.getPath(), game.getGameId().ifEmpty { null })

    /** Part of the grid's cover cache key, so a game shows RomM's cover once RomM has one. */
    fun coverKey(game: GameFile): String = RomMCovers.coverKey(romIdOf(game))

    /** RomM's cover for [game], downloading it first if needed; null if RomM has none. Blocking. */
    fun coverFile(game: GameFile): File? = RomMCovers.coverFile(romIdOf(game))
}
