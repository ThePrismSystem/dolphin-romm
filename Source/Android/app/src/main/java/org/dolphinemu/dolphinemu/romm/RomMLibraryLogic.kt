// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.dolphinemu.dolphinemu.ui.platform.PlatformTab

/** Paths of the form `romm://<file id>/<file name>`, which the native RomM glue streams. */
object RomMPaths {
    const val PREFIX = "romm://"

    // Formats that Dolphin reads through DirectIOFile and so can stream. NFS needs sibling
    // files and DOL/ELF are read differently, so they are left out.
    private val STREAMABLE_EXTENSIONS =
        setOf("iso", "gcm", "tgc", "wbfs", "ciso", "gcz", "wia", "rvz", "wad")

    fun isRomMPath(path: String): Boolean = path.startsWith(PREFIX)

    fun build(fileId: Long, fileName: String): String =
        "$PREFIX$fileId/${fileName.replace('/', '_')}"

    fun fileId(path: String): Long? {
        if (!isRomMPath(path)) return null
        val digits = path.substring(PREFIX.length).substringBefore('/')
        if (digits.isEmpty() || !digits.all { it in '0'..'9' }) return null
        return digits.toLongOrNull()
    }

    fun isSupportedFileName(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in STREAMABLE_EXTENSIONS
}

/** One file of the RomM-On-Demand catalog, as `romm_engine_list_files` describes it. */
@Serializable
data class RomMFile(
    @SerialName("file_id") val fileId: Long,
    @SerialName("rom_id") val romId: Long,
    val filename: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    @SerialName("platform_slug") val platformSlug: String? = null,
) {
    val path: String get() = RomMPaths.build(fileId, filename)
}

object RomMCatalog {
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(RomMFile.serializer())

    fun parse(text: String): List<RomMFile> = json.decodeFromString(serializer, text)

    fun encode(files: List<RomMFile>): String = json.encodeToString(serializer, files)

    fun playable(files: List<RomMFile>): List<RomMFile> =
        files.filter { RomMPaths.isSupportedFileName(it.filename) }
}

/** What the game list needs to know about a game to compare it with others. */
data class GameInfo(val path: String, val gameId: String, val revision: Int, val discNumber: Int)

/** Which RomM file and ROM a game ID was matched to. */
@Serializable
data class RomMGameLink(val romId: Long, val fileId: Long, val fileName: String = "")

object RomMGameList {
    /**
     * Drops RomM entries for which a local copy of the exact same game (game ID, revision and disc
     * number) exists, so that the local copy is the only one shown.
     */
    fun <T> hideRemoteDuplicates(games: List<T>, info: (T) -> GameInfo): List<T> {
        val localKeys = games.map(info)
            .filter { !RomMPaths.isRomMPath(it.path) && it.gameId.isNotEmpty() }
            .map { Triple(it.gameId, it.revision, it.discNumber) }
            .toSet()
        return games.filter {
            val game = info(it)
            !RomMPaths.isRomMPath(game.path) || game.gameId.isEmpty() ||
                Triple(game.gameId, game.revision, game.discNumber) !in localKeys
        }
    }

    /**
     * Maps each game ID found among the RomM entries to the RomM ROM its saves belong to.
     * Multi-disc and multi-revision games share their saves, so one ROM is chosen per game ID:
     * the first disc, then the newest revision, then the lowest file id.
     */
    fun <T> romIdsByGameId(
        games: List<T>,
        romIdOfFile: Map<Long, Long>,
        info: (T) -> GameInfo,
    ): Map<String, RomMGameLink> {
        val candidates = games.map(info).mapNotNull { game ->
            val fileId = RomMPaths.fileId(game.path) ?: return@mapNotNull null
            val romId = romIdOfFile[fileId] ?: return@mapNotNull null
            if (game.gameId.isEmpty()) null else Triple(game, fileId, romId)
        }
        return candidates
            .groupBy { it.first.gameId }
            .mapValues { (_, entries) ->
                val best = entries.sortedWith(
                    compareBy<Triple<GameInfo, Long, Long>> { it.first.discNumber }
                        .thenByDescending { it.first.revision }
                        .thenBy { it.second }
                ).first()
                RomMGameLink(best.third, best.second, best.first.path.substringAfterLast('/'))
            }
    }
}

/** Turns what the user typed as the server address, and the protocol probe's verdict, into the next sign-in step. */
object RomMServer {
    sealed interface Step {
        data class SignIn(val url: String, val allowHttp: Boolean) : Step
        data class AskHttp(val url: String) : Step
        data object CertificateFailure : Step
        data object Unreachable : Step
    }

    /**
     * The probe needs the address as typed: it only offers plain HTTP for an address without a
     * scheme, never for one that asked for https://.
     */
    fun probeTarget(input: String): String = input.trim().trimEnd('/')

    /** A base URL for what the user typed; a bare host becomes https://. */
    fun normalize(input: String): String {
        val trimmed = probeTarget(input)
        return if (trimmed.contains("://")) trimmed else "https://$trimmed"
    }

    fun nextStep(input: String, probeStatus: Int): Step {
        val url = normalize(input)
        return when (probeStatus) {
            RomMNative.PROTOCOL_HTTPS_AVAILABLE -> Step.SignIn(url, allowHttp = url.startsWith("http://"))
            RomMNative.PROTOCOL_HTTP_APPROVAL_REQUIRED -> Step.AskHttp("http://" + url.substringAfter("://"))
            RomMNative.PROTOCOL_CERTIFICATE_FAILURE -> Step.CertificateFailure
            else -> Step.Unreachable
        }
    }
}

/** How far Dolphin has got reading the details (header, banner) of RomM games it hadn't cached. */
data class ScanProgress(val read: Int, val total: Int) {
    val fraction: Float get() = if (total == 0) 1f else read.toFloat() / total
}

/** Counts the RomM games a game-list scan has to read, as their files get opened. */
/** Progress over every game being read, and for each game-grid tab with games being read. */
data class LibraryScan(val overall: ScanProgress, val byTab: Map<PlatformTab, ScanProgress>)

class ScanCounter(private val toRead: Map<Long, PlatformTab?>) {
    private val opened = HashSet<Long>()

    val total: Int get() = toRead.size

    fun record(openedFileIds: LongArray): LibraryScan {
        openedFileIds.filterTo(opened) { it in toRead }
        val byTab = toRead.entries
            .mapNotNull { (fileId, tab) -> tab?.let { it to fileId } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, fileIds) -> ScanProgress(fileIds.count { it in opened }, fileIds.size) }
        return LibraryScan(ScanProgress(opened.size, toRead.size), byTab)
    }

    companion object {
        /** Dolphin only reads games its game list cache doesn't hold yet. */
        fun forScan(catalog: List<RomMFile>, cachedPaths: Set<String>, tabsByFolder: Map<String, PlatformTab>) =
            ScanCounter(
                catalog.filter { it.path !in cachedPaths }
                    .associate { it.fileId to tabsByFolder[it.platformSlug] }
            )
    }
}

/** A RomM platform: its slug, such as "ngc", and the folder its games are stored under, such as "gc". */
@Serializable
data class RemotePlatform(val slug: String, @SerialName("fs_slug") val fsSlug: String, val id: Long = 0)

object RomMPlatforms {
    private val TABS = mapOf("ngc" to PlatformTab.GAMECUBE, "wii" to PlatformTab.WII)

    /** The game-grid tab for each library folder; the catalog names games' platforms by folder. */
    fun tabsByFolder(platforms: List<RemotePlatform>): Map<String, PlatformTab> =
        platforms.mapNotNull { platform -> TABS[platform.slug]?.let { platform.fsSlug to it } }.toMap()

    /** The ids of the platforms the game grid shows, for filtering RomM's ROM list. */
    fun libraryPlatformIds(platforms: List<RemotePlatform>): List<Long> =
        platforms.filter { it.slug in TABS }.map { it.id }
}

/** The lines of the progress list on the RomM screen: sign-in, library list, game details. */
object LibrarySteps {
    enum class State { DONE, ACTIVE, FAILED }
    enum class Kind { SIGNING_IN, SIGNED_IN, DOWNLOADING, FOUND, READING, READY, FAILED }

    data class Step(
        val state: State,
        val kind: Kind,
        val count: Int = 0,
        val total: Int = 0,
        val message: String = "",
    )

    fun of(status: RomMManager.Status, scan: ScanProgress?): List<Step> {
        val signedIn = Step(State.DONE, Kind.SIGNED_IN)
        return when (status) {
            RomMManager.Status.NotConfigured -> emptyList()
            RomMManager.Status.SigningIn -> listOf(Step(State.ACTIVE, Kind.SIGNING_IN))
            RomMManager.Status.DownloadingList -> listOf(signedIn, Step(State.ACTIVE, Kind.DOWNLOADING))
            is RomMManager.Status.Connected -> listOf(
                signedIn,
                Step(State.DONE, Kind.FOUND, count = status.gameCount),
                if (scan == null) Step(State.DONE, Kind.READY)
                else Step(State.ACTIVE, Kind.READING, count = scan.read, total = scan.total),
            )
            is RomMManager.Status.Failed -> {
                val failure = Step(State.FAILED, Kind.FAILED, message = status.message)
                if (status.signInRejected) listOf(failure) else listOf(signedIn, failure)
            }
        }
    }
}

/** The library list is downloaded again in the background once it's a day old. */
object CatalogAge {
    private const val MAX_AGE_MS = 24 * 60 * 60 * 1000L

    fun isStale(lastSyncMs: Long, nowMs: Long): Boolean =
        lastSyncMs <= 0 || nowMs < lastSyncMs || nowMs - lastSyncMs >= MAX_AGE_MS
}

/** RomM's cover images: where the server keeps them and what they're called on the device. */
object RomMCoverPaths {
    private val json = Json { ignoreUnknownKeys = true }
    private const val NOT_IN_URLS = "\"<>\\^`{|}#"

    /** The covers listed on one page of RomM's ROM list, by ROM id, and the list's size. */
    data class CoverPage(val covers: Map<Long, String>, val items: Int, val total: Int)

    /** Percent-encodes a server path as RomM gives it (with a raw space in `?ts=`) for a request. */
    fun encode(path: String): String = buildString {
        for (byte in path.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt() and 0xff
            if (c in 0x21..0x7e && c.toChar() !in NOT_IN_URLS) append(c.toChar())
            else append('%').append("%02X".format(c))
        }
    }

    /** The cover's file on the device; a new cover (its path changes with its timestamp) gets a new one. */
    fun fileName(romId: Long, coverPath: String): String = "$romId-${Integer.toHexString(coverPath.hashCode())}.img"

    fun coversOnPage(page: String): CoverPage {
        val root = json.parseToJsonElement(page).jsonObject
        val items = root.getValue("items").jsonArray
        val covers = items.mapNotNull { item ->
            val rom = item.jsonObject
            // The small cover is about the size of a grid card.
            val path = rom["path_cover_small"]?.jsonPrimitive?.contentOrNull
            if (path.isNullOrEmpty()) null else rom.getValue("id").jsonPrimitive.long to path
        }.toMap()
        return CoverPage(covers, items.size, root.getValue("total").jsonPrimitive.int)
    }

    /** Downloaded cover files that no listed cover uses any more. */
    fun stale(existing: Set<String>, covers: Map<Long, String>): Set<String> =
        existing - covers.map { (romId, path) -> fileName(romId, path) }.toSet()
}

/**
 * Runs [load] once, the first time [ensure] is called while [ready]. A call before that loads
 * nothing and doesn't count, so the load runs again on a later call.
 */
class LoadWhenReady(private val ready: () -> Boolean, private val load: () -> Unit) {
    @Volatile private var loaded = false

    fun ensure() {
        if (loaded || !ready()) return
        synchronized(this) {
            if (loaded) return
            load()
            loaded = true
        }
    }
}
