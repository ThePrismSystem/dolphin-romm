// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm

import io.github.theprismsystem.romm.RomMFile
import io.github.theprismsystem.romm.RomMGameLink
import io.github.theprismsystem.romm.RomMGameList
import io.github.theprismsystem.romm.RomMPaths

/** What the game list needs to know about a game to compare it with others. */
data class GameInfo(val path: String, val gameId: String, val revision: Int, val discNumber: Int)

/** Dolphin's side of the RomM library rules. */
object DolphinRomMRules {
    private val EXTENSIONS = setOf("iso", "gcm", "tgc", "wbfs", "ciso", "gcz", "wia", "rvz", "wad")

    /** The game-grid tab (a PlatformTab name) of each RomM platform Dolphin plays. */
    val TABS_BY_SLUG = mapOf("ngc" to "GAMECUBE", "wii" to "WII")

    /**
     * RomM's name for a game, if it has one. Dolphin names games by their game ID, and many hacks
     * still have the ID of the original.
     */
    fun name(file: RomMFile): String? = file.romName?.takeIf { it.isNotBlank() }

    fun isSupportedFileName(name: String): Boolean = RomMPaths.hasExtension(name, EXTENSIONS)

    /**
     * Drops the RomM entry of every game that has a local copy with the same game ID, revision and
     * disc number, so that only the local copy is shown.
     */
    fun <T> visibleGames(games: List<T>, romIdOfFile: Map<Long, Long>, info: (T) -> GameInfo): List<T> =
        RomMGameList.hideRemoteDuplicates(games, romIdOfFile, { info(it).path }) { key(info(it)) }

    private fun key(info: GameInfo) =
        if (info.gameId.isEmpty()) null else Triple(info.gameId, info.revision, info.discNumber)

    /**
     * The ROM of the first disc for the ROM of each later disc, as the discs of a game share its
     * saves. A hack can have the game ID of its original, so the disc with the most similar name counts.
     */
    fun <T> firstDiscs(games: List<T>, romIdOfFile: Map<Long, Long>, info: (T) -> GameInfo): Map<Long, Long> {
        fun romOf(game: T) = RomMPaths.fileId(info(game).path)?.let { romIdOfFile[it] }
        val (first, later) = games.filter { info(it).gameId.isNotEmpty() && romOf(it) != null }
            .partition { info(it).discNumber == 0 }
        val firstById = first.groupBy { info(it).gameId }
        return later.mapNotNull { disc ->
            val match = RomMGameList.mostSimilar(info(disc).path, firstById[info(disc).gameId].orEmpty()) { info(it).path }
            match?.let { romOf(disc)!! to romOf(it)!! }
        }.toMap()
    }

    /**
     * The RomM ROM each game ID's saves belong to: that of the first disc, then of the newest
     * revision. Local games that share their ID with several ROMs also have a link by their path.
     */
    fun <T> links(games: List<T>, romIdOfFile: Map<Long, Long>, info: (T) -> GameInfo): Map<String, RomMGameLink> =
        RomMGameList.linksByKey(
            games,
            romIdOfFile,
            { info(it).path },
            { info(it).gameId.ifEmpty { null } },
            compareBy<T> { info(it).discNumber }.thenByDescending { info(it).revision },
        ) + RomMGameList.linksOfLocalGames(games, romIdOfFile, { info(it).path }) { key(info(it)) }
}
