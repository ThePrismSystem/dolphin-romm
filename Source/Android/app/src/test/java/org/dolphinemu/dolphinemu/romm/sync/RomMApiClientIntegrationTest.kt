// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm.sync

import org.dolphinemu.dolphinemu.romm.RomMCredentials
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Talks to a live RomM server: set ROMM_TEST_URL, ROMM_TEST_USER, ROMM_TEST_PASSWORD and
 * ROMM_TEST_ROM_ID (a GameCube ROM whose game ID is ROMM_TEST_GAME_ID). Skipped otherwise.
 * It uploads saves and states to that ROM.
 */
class RomMApiClientIntegrationTest {
    private lateinit var api: RomMApiClient
    private var romId = 0L
    private lateinit var gameId: String

    @Before
    fun setUp() {
        val url = System.getenv("ROMM_TEST_URL")
        val user = System.getenv("ROMM_TEST_USER")
        val password = System.getenv("ROMM_TEST_PASSWORD")
        assumeTrue(!url.isNullOrEmpty() && !user.isNullOrEmpty() && !password.isNullOrEmpty())
        api = RomMApiClient(RomMCredentials(url!!, user!!, password!!, allowHttp = true))
        romId = System.getenv("ROMM_TEST_ROM_ID")?.toLongOrNull() ?: 1L
        gameId = System.getenv("ROMM_TEST_GAME_ID") ?: "GTSE01"
    }

    @Test
    fun listsPlatformsWithTheirFolderNames() {
        val platforms = api.listPlatforms()
        assertTrue(platforms.isNotEmpty())
        assertTrue(platforms.all { it.slug.isNotBlank() && it.fsSlug.isNotBlank() })
    }

    @Test
    fun saveSetRoundTripsWithMatchingHashes() {
        val unique = System.nanoTime().toString()
        val entries = listOf(
            ArchiveEntry("GC/USA/Card A/01-${gameId.take(4)}-a.gci", (gameId + unique).toByteArray()),
            ArchiveEntry("GC/USA/Card A/01-${gameId.take(4)}-b.gci", "second $unique".toByteArray()),
        )
        val localHash = RomMHash.zipContents(entries)

        val uploaded = api.uploadSave(romId, "Integration.saves.zip", SaveArchive.write(entries))
        assertEquals(localHash, uploaded.contentHash)

        val newest = RemoteSelection.newestSave(api.listSaves(romId))
        assertEquals(uploaded.id, newest?.id)
        assertEquals(localHash, newest?.contentHash)

        val downloaded = SaveArchive.read(api.downloadSave(newest!!.id))
        assertEquals(localHash, RomMHash.zipContents(downloaded))
    }

    @Test
    fun stateRoundTripsAndReplacesItsSlot() {
        val first = "state one ${System.nanoTime()}".toByteArray()
        val second = "state two ${System.nanoTime()}".toByteArray()
        val name = "$gameId.s07"

        api.uploadState(romId, name, first)
        val replaced = api.uploadState(romId, name, second)
        assertEquals(RomMHash.file(second), replaced.contentHash)

        val slot = RemoteSelection.newestStatesBySlot(api.listStates(romId), gameId)[7]
        assertEquals(replaced.id, slot?.id)
        assertArrayEquals(second, api.downloadState(slot!!.id))
    }
}
