// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm.sync

import io.github.theprismsystem.romm.sync.SaveTarget
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SyncStateMigrationTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun migratesTheOldSyncState() {
        val old = """{"synced":{"7|saves":"abc","7|state|GALE01|1":"def"},""" +
            """"pending":[{"gameId":"GALE01","platform":0,"romId":7,"baseName":"Melee"}],""" +
            """"declined":{"9|saves":"ghi"}}"""

        val migrated = json.parseToJsonElement(SyncStateMigration.migrate(old)!!).jsonObject

        assertEquals(json.parseToJsonElement(old).jsonObject["synced"], migrated["synced"])
        assertEquals(json.parseToJsonElement(old).jsonObject["declined"], migrated["declined"])
        val pending = migrated.getValue("pending").jsonArray.map {
            json.decodeFromJsonElement(SaveTarget.serializer(), it)
        }
        assertEquals(listOf(SaveTarget("GALE01", 7, "GALE01", "Melee", detail = "0")), pending)
    }

    @Test
    fun leavesTheNewFormatAlone() {
        val current = """{"synced":{},"pending":[{"key":"GALE01","romId":7,"title":"Melee",""" +
            """"baseName":"Melee","detail":"0"}],"declined":{}}"""
        assertNull(SyncStateMigration.migrate(current))
    }

    @Test
    fun leavesAnUnreadableFileAlone() {
        assertNull(SyncStateMigration.migrate("not json"))
    }
}
