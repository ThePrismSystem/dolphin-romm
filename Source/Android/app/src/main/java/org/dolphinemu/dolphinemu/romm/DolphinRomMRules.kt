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
     * Drops RomM entries for which a local copy of the exact same game (game ID, revision and disc
     * number) exists, so that the local copy is the only one shown.
     */
    fun <T> visibleGames(games: List<T>, info: (T) -> GameInfo): List<T> =
        RomMGameList.hideRemoteDuplicates(games, { info(it).path }) { game ->
            info(game).takeIf { it.gameId.isNotEmpty() }?.let { Triple(it.gameId, it.revision, it.discNumber) }
        }

    /**
     * The RomM ROM each game ID's saves belong to. Multi-disc and multi-revision games share their
     * saves, so one ROM is chosen per game ID: the first disc, then the newest revision.
     */
    fun <T> links(games: List<T>, romIdOfFile: Map<Long, Long>, info: (T) -> GameInfo): Map<String, RomMGameLink> =
        RomMGameList.linksByKey(
            games,
            romIdOfFile,
            { info(it).path },
            { info(it).gameId.ifEmpty { null } },
            compareBy<T> { info(it).discNumber }.thenByDescending { info(it).revision },
        )
}
