// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RomMHashTest {
    @Test
    fun matchesRomMsZipContentHash() {
        // Value computed by RomM 5.5.2 (hash_zip_contents) for this exact archive content.
        val entries = listOf(ArchiveEntry("GC/USA/Card A/01-GTSE-test.gci", "GTSE01save-bytes-1".toByteArray()))
        assertEquals("ee5982b7555f629990cd5cbff1cc26cf", RomMHash.zipContents(entries))
    }

    @Test
    fun zipHashIgnoresEntryOrder() {
        val a = ArchiveEntry("b", byteArrayOf(1))
        val b = ArchiveEntry("a", byteArrayOf(2))
        assertEquals(RomMHash.zipContents(listOf(a, b)), RomMHash.zipContents(listOf(b, a)))
    }

    @Test
    fun matchesRomMsPlainFileHash() {
        assertEquals("678ee8543f144abb7815eb7aa195c5a6", RomMHash.file("state-bytes-slot3".toByteArray()))
    }

    @Test
    fun archivesRoundTripAndHashTheSame() {
        val entries = listOf(
            ArchiveEntry("title/00010000/52545345/data/banner.bin", byteArrayOf(1, 2, 3)),
            ArchiveEntry("title/00010000/52545345/data/save.dat", ByteArray(5000) { it.toByte() }),
        )
        val read = SaveArchive.read(SaveArchive.write(entries))
        assertEquals(entries.map { it.name }, read.map { it.name })
        assertArrayEquals(entries[1].data, read[1].data)
        assertEquals(RomMHash.zipContents(entries), RomMHash.zipContents(read))
    }
}

class SyncDecisionTest {
    @Test
    fun inSyncWhenBothSidesMatch() {
        assertEquals(SyncAction.NOTHING, SyncDecision.decide(local = "a", remote = "a", synced = null))
        assertEquals(SyncAction.NOTHING, SyncDecision.decide(local = null, remote = null, synced = "x"))
    }

    @Test
    fun takesWhicheverSideIsTheOnlyOneWithASave() {
        assertEquals(SyncAction.DOWNLOAD, SyncDecision.decide(local = null, remote = "r", synced = null))
        assertEquals(SyncAction.UPLOAD, SyncDecision.decide(local = "l", remote = null, synced = null))
    }

    @Test
    fun followsTheSideThatChangedSinceTheLastSync() {
        assertEquals(SyncAction.DOWNLOAD, SyncDecision.decide(local = "old", remote = "new", synced = "old"))
        assertEquals(SyncAction.UPLOAD, SyncDecision.decide(local = "new", remote = "old", synced = "old"))
    }

    @Test
    fun conflictsWhenBothChangedOrNeverSynced() {
        assertEquals(SyncAction.CONFLICT, SyncDecision.decide(local = "l", remote = "r", synced = "s"))
        assertEquals(SyncAction.CONFLICT, SyncDecision.decide(local = "l", remote = "r", synced = null))
    }
}

class RemoteSelectionTest {
    private fun asset(id: Long, name: String, emulator: String? = "dolphin", updated: String, hash: String = "h$id") =
        RemoteAsset(id = id, fileName = name, emulator = emulator, contentHash = hash, updatedAt = updated)

    @Test
    fun picksTheNewestDolphinSave() {
        val saves = listOf(
            asset(1, "Game.saves [1].zip", updated = "2026-12-17T11:29:23+00:00"),
            asset(2, "Game.saves [2].zip", updated = "2026-12-17T12:00:00.5+00:00"),
            asset(3, "Game.srm", emulator = "mgba", updated = "2026-12-18T00:00:00+00:00"),
        )
        assertEquals(2L, RemoteSelection.newestSave(saves)?.id)
        assertNull(RemoteSelection.newestSave(emptyList()))
    }

    @Test
    fun groupsStatesBySlotForThisGame() {
        val states = listOf(
            asset(1, "GALE01.s01", updated = "2026-12-17T10:00:00+00:00"),
            asset(2, "GALE01 [2026-12-17_11-00-00].s01", updated = "2026-12-17T11:00:00+00:00"),
            asset(3, "GALE01.s10", updated = "2026-12-17T09:00:00+00:00"),
            asset(4, "GALP01.s02", updated = "2026-12-17T09:00:00+00:00"),
            asset(5, "GALE01.s02", emulator = "other", updated = "2026-12-17T09:00:00+00:00"),
        )
        val bySlot = RemoteSelection.newestStatesBySlot(states, "GALE01")
        assertEquals(setOf(1, 10), bySlot.keys)
        assertEquals(2L, bySlot[1]?.id)
        assertEquals(3L, bySlot[10]?.id)
    }
}

class SaveSetsTest {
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

        val members = SaveSets.gameCubeMembers(user, "GALE01")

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

        val members = SaveSets.wiiMembers(nand, "RMGE01", isWad = false)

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
            SaveSets.wiiMembers(nand, "WABE", isWad = true).map { it.name },
        )
    }

    @Test
    fun acceptsOnlyMembersThatBelongToTheGame() {
        assertTrue(SaveSets.isGameCubeMember("GC/USA/Card A/01-GALE-melee.gci"))
        assertTrue(SaveSets.isGameCubeMember("GC/JAP/Card B/x.gci"))
        assertFalse(SaveSets.isGameCubeMember("GC/USA/Card A/../../Config/Dolphin.ini"))
        assertFalse(SaveSets.isGameCubeMember("GC/USA/Card A/sub/x.gci"))
        assertFalse(SaveSets.isGameCubeMember("Config/Dolphin.ini"))

        val prefix = "title/00010000/524d4745/data/"
        assertTrue(SaveSets.isWiiMember("${prefix}sub/save.dat", "title/00010000/524d4745/data"))
        assertFalse(SaveSets.isWiiMember("${prefix}../content/title.tmd", "title/00010000/524d4745/data"))
        assertFalse(SaveSets.isWiiMember("title/00010000/11111111/data/x", "title/00010000/524d4745/data"))
    }

    @Test
    fun applyingASetReplacesTheGamesFilesOnly() {
        val user = temp.newFolder("user")
        val card = File(user, "GC/USA/Card A").apply { mkdirs() }
        File(card, "01-GALE-old.gci").writeBytes(gci("GALE", "01", "old"))
        File(card, "01-GZLE-zelda.gci").writeBytes(gci("GZLE", "01", "keep"))

        val current = SaveSets.gameCubeMembers(user, "GALE01")
        val incoming = listOf(ArchiveEntry("GC/USA/Card A/01-GALE-new.gci", gci("GALE", "01", "new")))
        SaveSets.apply(user, current, incoming) { SaveSets.isGameCubeMember(it) }

        assertFalse(File(card, "01-GALE-old.gci").exists())
        assertEquals("GALE01new", File(card, "01-GALE-new.gci").readText())
        assertEquals("GZLE01keep", File(card, "01-GZLE-zelda.gci").readText())
    }

    @Test
    fun refusesArchivesWithForeignMembers() {
        val user = temp.newFolder("user")
        val evil = listOf(ArchiveEntry("Config/Dolphin.ini", byteArrayOf(1)))
        val applied = SaveSets.apply(user, emptyList(), evil) { SaveSets.isGameCubeMember(it) }
        assertFalse(applied)
        assertFalse(File(user, "Config/Dolphin.ini").exists())
    }
}

class BootHoldsTest {
    private var now = 0L
    private val holds = BootHolds(now = { now }, freshForMs = 60_000)

    @Test
    fun firstBootOfAGameStartsTheDownload() {
        assertEquals(BootHolds.Hold.START, holds.hold("romm://1/a.iso") {})
    }

    @Test
    fun bootWaitsWhileTheDownloadRunsAndOnlyTheLatestResumeIsReturned() {
        val resumed = mutableListOf<String>()
        holds.hold("game") { resumed += "first" }
        assertEquals(BootHolds.Hold.WAIT, holds.hold("game") { resumed += "second" })
        holds.finished("game")?.invoke()
        assertEquals(listOf("second"), resumed)
    }

    @Test
    fun bootProceedsOnceAfterAFreshDownloadThenTheNextBootDownloadsAgain() {
        holds.hold("game") {}
        holds.finished("game")
        now += 59_000
        assertEquals(BootHolds.Hold.PROCEED, holds.hold("game") {})
        assertEquals(BootHolds.Hold.START, holds.hold("game") {})
    }

    @Test
    fun aStaleDownloadIsRepeated() {
        holds.hold("game") {}
        holds.finished("game")
        now += 61_000
        assertEquals(BootHolds.Hold.START, holds.hold("game") {})
    }

    @Test
    fun gamesAreHeldIndependently() {
        holds.hold("a") {}
        assertEquals(BootHolds.Hold.START, holds.hold("b") {})
        assertNull(holds.finished("c"))
    }
}
