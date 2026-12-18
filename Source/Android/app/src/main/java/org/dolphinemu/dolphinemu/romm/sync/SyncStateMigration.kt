// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * Before the RomM kit, Dolphin stored saves waiting to upload by game ID and platform. The kit
 * reads them as SaveTargets, and could not read the whole file otherwise, losing which saves were
 * already in sync.
 */
object SyncStateMigration {
    /** The file in the kit's form, or null when it needs no change (or can't be read). */
    fun migrate(text: String): String? {
        val root = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
        val pending = root["pending"] as? JsonArray ?: return null
        if (pending.none { "gameId" in it.jsonObject }) return null
        val migrated = JsonArray(pending.map { entry ->
            val old = entry.jsonObject
            val gameId = old["gameId"] ?: return@map entry
            JsonObject(
                mapOf(
                    "key" to gameId,
                    "romId" to old.getValue("romId"),
                    "title" to gameId,
                    "baseName" to old.getValue("baseName"),
                    "detail" to JsonPrimitive(old["platform"]?.jsonPrimitive?.content ?: ""),
                )
            )
        })
        return JsonObject(root + ("pending" to migrated)).toString()
    }

    fun migrateFile(file: File) {
        val text = runCatching { file.readText() }.getOrNull() ?: return
        val migrated = migrate(text) ?: return
        val partial = File(file.parentFile, "${file.name}.migrating")
        partial.writeText(migrated)
        if (!partial.renameTo(file)) partial.delete()
    }
}
