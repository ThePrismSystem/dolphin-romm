// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm.sync

import io.github.theprismsystem.romm.sync.ArchiveEntry
import io.github.theprismsystem.romm.sync.SaveSets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DolphinSaveSetsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun gci(gameCode: String, maker: String, body: String): ByteArray =
        (gameCode + maker).toByteArray() + body.toByteArray()

    @Test
    fun selectsThisGamesGciFilesFromEveryRegionCard() {
        val user = temp.newFolder("user")
        File(user, "GC/USA/Card A").mkdirs()
        File(user, "GC/EUR/Card A").mkdirs()
        File(user, "GC/USA/Card A/01-GALE-melee.gci").writeBytes(gci("GALE", "01", "save"))
        File(user, "GC/USA/Card A/01-GZLE-zelda.gci").writeBytes(gci("GZLE", "01", "other game"))
        File(user, "GC/USA/Card A/8P-GALE-wrongmaker.gci").writeBytes(gci("GALE", "8P", "same code other maker"))
        File(user, "GC/EUR/Card A/01-GALE-melee.gci").writeBytes(gci("GALE", "01", "eur"))
        File(user, "GC/USA/Card A/notes.txt").writeText("GALE01")

        val members = DolphinSaveSets.gameCubeMembers(user, "GALE01")

        assertEquals(
            listOf("GC/EUR/Card A/01-GALE-melee.gci", "GC/USA/Card A/01-GALE-melee.gci"),
            members.map { it.name },
        )
    }

    @Test
    fun selectsTheWiiTitlesDataFolder() {
        val nand = temp.newFolder("Wii")
        val data = File(nand, "title/00010000/524d4745/data")
        File(data, "sub").mkdirs()
        File(data, "banner.bin").writeBytes(byteArrayOf(1))
        File(data, "sub/save.dat").writeBytes(byteArrayOf(2))
        File(nand, "title/00010000/524d4745/content").mkdirs()
        File(nand, "title/00010000/524d4745/content/title.tmd").writeBytes(byteArrayOf(3))

        val members = DolphinSaveSets.wiiMembers(nand, "RMGE01", isWad = false)

        assertEquals(
            listOf("title/00010000/524d4745/data/banner.bin", "title/00010000/524d4745/data/sub/save.dat"),
            members.map { it.name },
        )
    }

    @Test
    fun findsWiiWareSavesUnderTheirOwnTitleType() {
        val nand = temp.newFolder("Wii")
        File(nand, "title/00010001/57414245/data").mkdirs()
        File(nand, "title/00010001/57414245/data/save.bin").writeBytes(byteArrayOf(9))

        assertEquals(
            listOf("title/00010001/57414245/data/save.bin"),
            DolphinSaveSets.wiiMembers(nand, "WABE", isWad = true).map { it.name },
        )
    }

    @Test
    fun acceptsOnlyMembersThatBelongToTheGame() {
        assertTrue(DolphinSaveSets.isGameCubeMember("GC/USA/Card A/01-GALE-melee.gci"))
        assertTrue(DolphinSaveSets.isGameCubeMember("GC/JAP/Card B/x.gci"))
        assertFalse(DolphinSaveSets.isGameCubeMember("GC/USA/Card A/../../Config/Dolphin.ini"))
        assertFalse(DolphinSaveSets.isGameCubeMember("GC/USA/Card A/sub/x.gci"))
        assertFalse(DolphinSaveSets.isGameCubeMember("Config/Dolphin.ini"))

        val prefix = "title/00010000/524d4745/data/"
        assertTrue(DolphinSaveSets.isWiiMember("${prefix}sub/save.dat", "title/00010000/524d4745/data"))
        assertFalse(DolphinSaveSets.isWiiMember("${prefix}../content/title.tmd", "title/00010000/524d4745/data"))
        assertFalse(DolphinSaveSets.isWiiMember("title/00010000/11111111/data/x", "title/00010000/524d4745/data"))
    }

    @Test
    fun applyingASetReplacesTheGamesFilesOnly() {
        val user = temp.newFolder("user")
        val card = File(user, "GC/USA/Card A").apply { mkdirs() }
        File(card, "01-GALE-old.gci").writeBytes(gci("GALE", "01", "old"))
        File(card, "01-GZLE-zelda.gci").writeBytes(gci("GZLE", "01", "keep"))

        val current = DolphinSaveSets.gameCubeMembers(user, "GALE01")
        val incoming = listOf(ArchiveEntry("GC/USA/Card A/01-GALE-new.gci", gci("GALE", "01", "new")))
        SaveSets.apply(user, current, incoming) { DolphinSaveSets.isGameCubeMember(it) }

        assertFalse(File(card, "01-GALE-old.gci").exists())
        assertEquals("GALE01new", File(card, "01-GALE-new.gci").readText())
        assertEquals("GZLE01keep", File(card, "01-GZLE-zelda.gci").readText())
    }

    @Test
    fun refusesArchivesWithForeignMembers() {
        val user = temp.newFolder("user")
        val evil = listOf(ArchiveEntry("Config/Dolphin.ini", byteArrayOf(1)))
        val applied = SaveSets.apply(user, emptyList(), evil) { DolphinSaveSets.isGameCubeMember(it) }
        assertFalse(applied)
        assertFalse(File(user, "Config/Dolphin.ini").exists())
    }
}
