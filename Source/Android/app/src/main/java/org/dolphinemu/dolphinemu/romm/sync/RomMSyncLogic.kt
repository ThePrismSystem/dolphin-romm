// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm.sync

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class ArchiveEntry(val name: String, val data: ByteArray)

/** A file on the device that belongs to a save set, named the way it travels in the archive. */
data class SaveMember(val name: String, val file: File)

/** Content hashes computed the way RomM computes `content_hash`, so the two can be compared. */
object RomMHash {
    private fun md5(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

    fun file(bytes: ByteArray): String = md5(bytes)

    /** RomM's `hash_zip_contents`: md5 over "name:md5(content)" lines of the sorted entries. */
    fun zipContents(entries: List<ArchiveEntry>): String =
        md5(entries.sortedBy { it.name }.joinToString("\n") { "${it.name}:${md5(it.data)}" }.toByteArray())
}

object SaveArchive {
    // Far past any real save set; stops a hostile archive from exhausting memory.
    private const val MAX_ENTRIES = 2000
    private const val MAX_TOTAL_BYTES = 256L * 1024 * 1024

    fun write(entries: List<ArchiveEntry>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for (entry in entries.sortedBy { it.name }) {
                zip.putNextEntry(ZipEntry(entry.name))
                zip.write(entry.data)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    /** Reads the file entries of an archive. Throws if it isn't one or is too large. */
    fun read(bytes: ByteArray): List<ArchiveEntry> {
        val entries = mutableListOf<ArchiveEntry>()
        var total = 0L
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                require(entries.size < MAX_ENTRIES) { "Too many entries in save archive" }
                val data = zip.readBytes()
                total += data.size
                require(total <= MAX_TOTAL_BYTES) { "Save archive too large" }
                entries.add(ArchiveEntry(entry.name, data))
            }
        }
        return entries
    }
}

enum class SyncAction { NOTHING, DOWNLOAD, UPLOAD, CONFLICT }

object SyncDecision {
    /**
     * Compares the device's copy, RomM's newest copy and the copy both last agreed on, each by
     * content hash (null when that side has none).
     */
    fun decide(local: String?, remote: String?, synced: String?): SyncAction = when {
        local == remote -> SyncAction.NOTHING
        local == null -> SyncAction.DOWNLOAD
        remote == null -> SyncAction.UPLOAD
        synced == local -> SyncAction.DOWNLOAD
        synced == remote -> SyncAction.UPLOAD
        else -> SyncAction.CONFLICT
    }
}

/** A save or state as RomM's API returns it. */
@Serializable
data class RemoteAsset(
    val id: Long,
    @SerialName("file_name") val fileName: String,
    val emulator: String? = null,
    val slot: String? = null,
    @SerialName("content_hash") val contentHash: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
)

object RemoteSelection {
    const val EMULATOR = "dolphin"

    // "GAMEID.s03", or with a capture stamp before the slot: "GAMEID [stamp].s03".
    private val STATE_SLOT = Regex("""\.s(\d{2})$""")

    private fun newestFirst(): Comparator<RemoteAsset> =
        compareByDescending<RemoteAsset> { asset ->
            asset.updatedAt?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() }
        }.thenByDescending { it.id }

    private fun isDolphin(asset: RemoteAsset) = asset.emulator.equals(EMULATOR, ignoreCase = true)

    fun newestSave(saves: List<RemoteAsset>): RemoteAsset? =
        saves.filter(::isDolphin).sortedWith(newestFirst()).firstOrNull()

    fun newestStatesBySlot(states: List<RemoteAsset>, gameId: String): Map<Int, RemoteAsset> =
        states.filter { isDolphin(it) && it.fileName.startsWith(gameId) }
            .mapNotNull { asset ->
                val slot = STATE_SLOT.find(asset.fileName)?.groupValues?.get(1)?.toInt()
                slot?.let { it to asset }
            }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, assets) -> assets.sortedWith(newestFirst()).first() }
}

/** Finds, reads and replaces a game's save files on the device. */
object SaveSets {
    private val GC_MEMBER = Regex("""^GC/(USA|EUR|JAP)/Card [AB]/[^/]+\.gci$""", RegexOption.IGNORE_CASE)
    private val WII_TITLE_TYPES = listOf("00010000", "00010001", "00010004")
    private const val GCI_ID_LENGTH = 6

    /** GCI files on the GameCube folder cards whose header names this game and maker. */
    fun gameCubeMembers(userDir: File, gameId: String): List<SaveMember> {
        if (gameId.length < GCI_ID_LENGTH) return emptyList()
        val wanted = gameId.substring(0, GCI_ID_LENGTH).toByteArray(Charsets.US_ASCII)
        val gc = File(userDir, "GC")
        return (gc.listFiles() ?: emptyArray())
            .filter { it.isDirectory }
            .flatMap { region ->
                listOf("Card A", "Card B").flatMap { card ->
                    (File(region, card).listFiles() ?: emptyArray()).filter { file ->
                        file.isFile && file.name.endsWith(".gci", ignoreCase = true) &&
                            readHeader(file, GCI_ID_LENGTH)?.contentEquals(wanted) == true
                    }.map { SaveMember("GC/${region.name}/$card/${it.name}", it) }
                }
            }
            .filter { isGameCubeMember(it.name) }
            .sortedBy { it.name }
    }

    /** Everything under the title's `data` folder in the emulated NAND. */
    fun wiiMembers(nandRoot: File, gameId: String, isWad: Boolean): List<SaveMember> {
        val dataPrefix = wiiDataPrefix(nandRoot, gameId, isWad) ?: return emptyList()
        val data = File(nandRoot, dataPrefix)
        if (!data.isDirectory) return emptyList()
        return data.walkTopDown()
            .filter { it.isFile }
            .map { SaveMember("$dataPrefix/${it.relativeTo(data).invariantSeparatorsPath}", it) }
            .sortedBy { it.name }
            .toList()
    }

    /** `title/<type>/<id>/data` for this game, preferring a title folder that already exists. */
    fun wiiDataPrefix(nandRoot: File, gameId: String, isWad: Boolean): String? {
        if (gameId.length < 4) return null
        val low = gameId.substring(0, 4).toByteArray(Charsets.US_ASCII).joinToString("") { "%02x".format(it) }
        val existing = WII_TITLE_TYPES.firstOrNull { File(nandRoot, "title/$it/$low").isDirectory }
        val type = existing ?: if (isWad) "00010001" else "00010000"
        return "title/$type/$low/data"
    }

    fun isGameCubeMember(name: String): Boolean = GC_MEMBER.matches(name) && isSafeRelative(name)

    fun isWiiMember(name: String, dataPrefix: String): Boolean =
        name.startsWith("$dataPrefix/") && name.length > dataPrefix.length + 1 && isSafeRelative(name)

    private fun isSafeRelative(name: String): Boolean =
        !name.startsWith("/") && !name.contains('\\') &&
            name.split('/').none { it.isEmpty() || it == "." || it == ".." }

    fun readEntries(members: List<SaveMember>): List<ArchiveEntry> =
        members.map { ArchiveEntry(it.name, it.file.readBytes()) }

    /**
     * Replaces the game's current files with the archive's. Refuses (and changes nothing) if any
     * member isn't one this game's set may contain.
     */
    fun apply(
        root: File,
        current: List<SaveMember>,
        incoming: List<ArchiveEntry>,
        allowed: (String) -> Boolean,
    ): Boolean {
        if (incoming.any { !allowed(it.name) }) return false
        for (member in current) member.file.delete()
        for (entry in incoming) {
            val target = File(root, entry.name)
            target.parentFile?.mkdirs()
            val partial = File(target.parentFile, ".${target.name}.romm-partial")
            partial.writeBytes(entry.data)
            if (!partial.renameTo(target)) {
                partial.delete()
                return false
            }
        }
        return true
    }

    private fun readHeader(file: File, length: Int): ByteArray? = runCatching {
        file.inputStream().use { input ->
            val header = ByteArray(length)
            if (input.readNBytesCompat(header) == length) header else null
        }
    }.getOrNull()

    private fun java.io.InputStream.readNBytesCompat(buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val count = read(buffer, total, buffer.size - total)
            if (count < 0) break
            total += count
        }
        return total
    }
}

/**
 * Tracks, per game, the RomM download that must finish before Dolphin boots it. A finished download
 * lets exactly one boot through, provided it finished less than [freshForMs] ago.
 */
class BootHolds(private val now: () -> Long, private val freshForMs: Long) {
    enum class Hold { START, WAIT, PROCEED }

    private class Entry(var resume: () -> Unit, var finishedAt: Long? = null)

    private val entries = HashMap<String, Entry>()

    /** [resume] replaces any earlier one for [key] and is handed back by [finished]. */
    @Synchronized
    fun hold(key: String, resume: () -> Unit): Hold {
        val entry = entries[key]
        val finishedAt = entry?.finishedAt
        return when {
            entry == null -> start(key, resume)
            finishedAt == null -> Hold.WAIT.also { entry.resume = resume }
            now() - finishedAt < freshForMs -> Hold.PROCEED.also { entries.remove(key) }
            else -> start(key, resume)
        }
    }

    /** Marks the download for [key] finished; returns the resume to run, if a boot is waiting. */
    @Synchronized
    fun finished(key: String): (() -> Unit)? {
        val entry = entries[key] ?: return null
        entry.finishedAt = now()
        return entry.resume
    }

    private fun start(key: String, resume: () -> Unit): Hold {
        entries[key] = Entry(resume)
        return Hold.START
    }
}
