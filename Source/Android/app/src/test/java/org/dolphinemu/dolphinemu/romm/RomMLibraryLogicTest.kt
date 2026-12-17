// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RomMPathsTest {
    @Test
    fun buildsAndParsesPaths() {
        val path = RomMPaths.build(42, "Wind Waker (USA).rvz")
        assertEquals("romm://42/Wind Waker (USA).rvz", path)
        assertTrue(RomMPaths.isRomMPath(path))
        assertEquals(42L, RomMPaths.fileId(path))
    }

    @Test
    fun rejectsMalformedPaths() {
        assertFalse(RomMPaths.isRomMPath("/sdcard/Games/game.iso"))
        assertNull(RomMPaths.fileId("/sdcard/Games/game.iso"))
        assertNull(RomMPaths.fileId("romm:///game.iso"))
        assertNull(RomMPaths.fileId("romm://12a/game.iso"))
        assertNull(RomMPaths.fileId("romm://-3/game.iso"))
    }

    @Test
    fun acceptsOnlyFormatsDolphinCanStream() {
        for (name in listOf("a.iso", "a.GCM", "a.rvz", "a.wia", "a.wbfs", "a.ciso", "a.gcz", "a.tgc", "a.wad")) {
            assertTrue(name, RomMPaths.isSupportedFileName(name))
        }
        for (name in listOf("a.nfs", "a.dol", "a.elf", "a.json", "manual.pdf", "noext")) {
            assertFalse(name, RomMPaths.isSupportedFileName(name))
        }
    }

    @Test
    fun keepsFileNamesUsableAsPathSegments() {
        assertEquals("romm://7/a_b.iso", RomMPaths.build(7, "a/b.iso"))
    }
}

class RomMCatalogTest {
    private val listing = """
        [
          {"file_id": 11, "rom_id": 5, "filename": "Melee.rvz", "size_bytes": 1459978240,
           "platform_slug": "ngc", "virtual_path": "/ngc/Melee.rvz", "md5_hash": null},
          {"file_id": 12, "rom_id": 6, "filename": "Manual.pdf", "size_bytes": 1000,
           "platform_slug": "ngc"},
          {"file_id": 13, "rom_id": 7, "filename": "Galaxy.wbfs", "size_bytes": 4699979776,
           "platform_slug": "wii", "category": null}
        ]
    """.trimIndent()

    @Test
    fun parsesTheEngineListingAndKeepsPlayableFiles() {
        val files = RomMCatalog.playable(RomMCatalog.parse(listing))
        assertEquals(listOf(11L, 13L), files.map { it.fileId })
        assertEquals(5L, files[0].romId)
        assertEquals(4699979776L, files[1].sizeBytes)
        assertEquals("romm://13/Galaxy.wbfs", files[1].path)
    }

    @Test
    fun roundTripsThroughItsStoredForm() {
        val files = RomMCatalog.parse(listing)
        assertEquals(files, RomMCatalog.parse(RomMCatalog.encode(files)))
    }
}

class RomMGameListTest {
    private fun game(path: String, id: String, revision: Int = 0, disc: Int = 0) =
        GameInfo(path, id, revision, disc)

    @Test
    fun hidesRomMCopiesOfGamesThatAreOnTheDevice() {
        val local = game("/sdcard/Melee.iso", "GALE01")
        val remote = game("romm://1/Melee.rvz", "GALE01")
        val otherRegion = game("romm://2/Melee (Europe).rvz", "GALP01")
        val otherRevision = game("romm://3/Melee (Rev 2).rvz", "GALE01", revision = 2)
        val disc2 = game("romm://4/Game (Disc 2).rvz", "GXXE01", disc = 1)
        val localDisc1 = game("/sdcard/Game (Disc 1).iso", "GXXE01", disc = 0)

        val all = listOf(local, remote, otherRegion, otherRevision, disc2, localDisc1)
        val shown = RomMGameList.hideRemoteDuplicates(all) { it }

        assertEquals(listOf(local, otherRegion, otherRevision, disc2, localDisc1), shown)
    }

    @Test
    fun leavesGamesWithoutAnIdAlone() {
        val a = game("/sdcard/homebrew.iso", "")
        val b = game("romm://9/homebrew.iso", "")
        assertEquals(listOf(a, b), RomMGameList.hideRemoteDuplicates(listOf(a, b)) { it })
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

        val map = RomMGameList.romIdsByGameId(games, romOfFile) { it }

        assertEquals(100L, map["GXXE01"]?.romId)
        assertEquals(1L, map["GXXE01"]?.fileId)
        assertEquals(400L, map["GALE01"]?.romId)
        assertNull(map["GUNK01"])
    }
}

class RomMServerTest {
    @Test
    fun probesTheAddressAsTypedSoABareHostCanFallBackToHttp() {
        assertEquals("10.0.2.2:18080", RomMServer.probeTarget(" 10.0.2.2:18080/ "))
        assertEquals("https://romm.example", RomMServer.probeTarget("https://romm.example/"))
    }

    @Test
    fun signsInOverHttpsForABareHostThatAnswersOverHttps() {
        assertEquals(
            RomMServer.Step.SignIn("https://romm.example", allowHttp = false),
            RomMServer.nextStep("romm.example", RomMNative.PROTOCOL_HTTPS_AVAILABLE)
        )
    }

    @Test
    fun signsInOverHttpWhenTheUserTypedHttp() {
        assertEquals(
            RomMServer.Step.SignIn("http://192.168.1.5:8080", allowHttp = true),
            RomMServer.nextStep("http://192.168.1.5:8080/", RomMNative.PROTOCOL_HTTPS_AVAILABLE)
        )
    }

    @Test
    fun asksBeforeUsingHttpForABareHost() {
        assertEquals(
            RomMServer.Step.AskHttp("http://10.0.2.2:18080"),
            RomMServer.nextStep("10.0.2.2:18080", RomMNative.PROTOCOL_HTTP_APPROVAL_REQUIRED)
        )
    }

    @Test
    fun reportsCertificateAndUnreachableFailures() {
        assertEquals(
            RomMServer.Step.CertificateFailure,
            RomMServer.nextStep("romm.example", RomMNative.PROTOCOL_CERTIFICATE_FAILURE)
        )
        assertEquals(
            RomMServer.Step.Unreachable,
            RomMServer.nextStep("romm.example", RomMNative.PROTOCOL_UNAVAILABLE)
        )
        assertEquals(RomMServer.Step.Unreachable, RomMServer.nextStep("romm.example", -7))
    }
}
