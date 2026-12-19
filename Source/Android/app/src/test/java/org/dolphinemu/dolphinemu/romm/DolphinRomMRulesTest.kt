// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm

import io.github.theprismsystem.romm.RomMFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DolphinRomMRulesTest {
    private fun game(path: String, id: String, revision: Int = 0, disc: Int = 0) =
        GameInfo(path, id, revision, disc)

    @Test
    fun acceptsOnlyFormatsDolphinCanStream() {
        for (name in listOf("a.iso", "a.GCM", "a.rvz", "a.wia", "a.wbfs", "a.ciso", "a.gcz", "a.tgc", "a.wad")) {
            assertTrue(name, DolphinRomMRules.isSupportedFileName(name))
        }
        for (name in listOf("a.nfs", "a.dol", "a.elf", "a.json", "manual.pdf", "noext")) {
            assertFalse(name, DolphinRomMRules.isSupportedFileName(name))
        }
    }

    @Test
    fun hidesRomMCopiesOfGamesThatAreOnTheDevice() {
        val local = game("/sdcard/Melee.iso", "GALE01")
        val remote = game("romm://1/Melee.rvz", "GALE01")
        val otherRegion = game("romm://2/Melee (Europe).rvz", "GALP01")
        val otherRevision = game("romm://3/Melee (Rev 2).rvz", "GALE01", revision = 2)
        val disc2 = game("romm://4/Game (Disc 2).rvz", "GXXE01", disc = 1)
        val localDisc1 = game("/sdcard/Game (Disc 1).iso", "GXXE01", disc = 0)

        val all = listOf(local, remote, otherRegion, otherRevision, disc2, localDisc1)
        val shown = DolphinRomMRules.visibleGames(all, emptyMap()) { it }

        assertEquals(listOf(local, otherRegion, otherRevision, disc2, localDisc1), shown)
    }

    @Test
    fun namesGamesTheWayRomMDoes() {
        fun name(romName: String?) =
            DolphinRomMRules.name(RomMFile(fileId = 1, romId = 2, filename = "game.iso", sizeBytes = 3, romName = romName))

        // This hack has the game ID and banner of Pokémon XD.
        assertEquals("Pokémon XG: Next Gen", name("Pokémon XG: Next Gen"))
        assertNull(name(null))
        assertNull(name(" "))
    }

    @Test
    fun laterDiscsUseTheSavesOfTheirFirstDisc() {
        val romOfFile = (1L..7L).associateWith { it * 100 }
        val games = listOf(
            game("romm://1/Tales of Symphonia (US) (MD-1).rvz", "GQSEAF"),
            game("romm://2/Tales of Symphonia (US) (MD-2).rvz", "GQSEAF", disc = 1),
            game("romm://3/Tales of Symphonia Redux (Hack) (MD-1).iso", "GQSEAF"),
            game("romm://4/Tales of Symphonia Redux (Hack) (MD-2).iso", "GQSEAF", disc = 1),
            game("romm://5/Pokemon XD - Gale of Darkness (US).rvz", "GXXE01"),
            game("romm://6/Pokemon XG - Next Gen (Hack).iso", "GXXE01"),
            game("romm://7/Baten Kaitos Origins (US) (MD-2).rvz", "GK4E01", disc = 1),
            game("/sdcard/Tales of Symphonia (Disc 1).iso", "GQSEAF"),
        )
        assertEquals(mapOf(200L to 100L, 400L to 300L), DolphinRomMRules.firstDiscs(games, romOfFile) { it })
    }

    @Test
    fun aLocalGameIsLinkedToItsOwnRomWhenAHackHasTheSameId() {
        val romOfFile = mapOf(5L to 500L, 6L to 600L)
        val games = listOf(
            game("/sdcard/Pokemon XG.iso", "GXXE01"),
            game("/sdcard/Pokemon XD (USA).iso", "GXXE01"),
            game("romm://5/Pokemon XD - Gale of Darkness (US).rvz", "GXXE01"),
            game("romm://6/Pokemon XG - Next Gen (Hack).iso", "GXXE01"),
        )
        val links = DolphinRomMRules.links(games, romOfFile) { it }
        assertEquals(500L, links["GXXE01"]?.romId)
        assertEquals(600L, links["/sdcard/Pokemon XG.iso"]?.romId)
        assertEquals(500L, links["/sdcard/Pokemon XD (USA).iso"]?.romId)
    }

    @Test
    fun leavesGamesWithoutAnIdAlone() {
        val a = game("/sdcard/homebrew.iso", "")
        val b = game("romm://9/homebrew.iso", "")
        assertEquals(listOf(a, b), DolphinRomMRules.visibleGames(listOf(a, b), emptyMap()) { it })
    }

    @Test
    fun mapsGameIdsToTheRomOfTheFirstDisc() {
        val romOfFile = mapOf(1L to 100L, 2L to 200L, 3L to 300L, 4L to 400L)
        val games = listOf(
            game("/sdcard/Melee.iso", "GALE01"),
            game("romm://2/Game (Disc 2).rvz", "GXXE01", disc = 1),
            game("romm://1/Game (Disc 1).rvz", "GXXE01", disc = 0),
            game("romm://3/Melee.rvz", "GALE01"),
            game("romm://4/Melee (Rev 1).rvz", "GALE01", revision = 1),
            game("romm://99/Unknown.rvz", "GUNK01"),
        )

        val links = DolphinRomMRules.links(games, romOfFile) { it }

        assertEquals(100L, links["GXXE01"]?.romId)
        assertEquals(1L, links["GXXE01"]?.fileId)
        assertEquals(400L, links["GALE01"]?.romId)
        assertNull(links["GUNK01"])
    }

    @Test
    fun namesTheGridTabOfEachPlatform() {
        assertEquals(mapOf("ngc" to "GAMECUBE", "wii" to "WII"), DolphinRomMRules.TABS_BY_SLUG)
    }
}
