// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm.sync

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.dolphinemu.dolphinemu.DolphinApplication
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.romm.RomMManager
import org.dolphinemu.dolphinemu.romm.RomMNative
import org.dolphinemu.dolphinemu.romm.RomMPaths
import org.dolphinemu.dolphinemu.services.GameFileCacheManager
import org.dolphinemu.dolphinemu.ui.platform.Platform
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import org.dolphinemu.dolphinemu.utils.Log
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** A game whose saves sync with RomM: who it is on the device and which RomM ROM it belongs to. */
@Serializable
data class SyncTarget(val gameId: String, val platform: Int, val romId: Long, val baseName: String) {
    val isGameCube: Boolean get() = platform == Platform.GAMECUBE.toInt() || platform == Platform.TRIFORCE.toInt()
    val isWad: Boolean get() = platform == Platform.WIIWARE.toInt()
}

@Serializable
private data class SyncStateFile(
    val synced: Map<String, String> = emptyMap(),
    val pending: List<SyncTarget> = emptyList(),
)

/**
 * Moves a game's in-game saves and save states between the device and RomM: down before the game
 * boots, up after it exits. Nothing here ever stops a game from booting.
 */
object RomMSaveSync {
    private const val PULL_TIMEOUT_MS = 20_000L
    private const val STATE_SLOTS = 10
    private const val HOLD_FRESH_MS = 60_000L

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val holds = BootHolds(System::currentTimeMillis, HOLD_FRESH_MS)

    /**
     * Writes from a pull are applied through this gate. Once the game boots (or the pull times
     * out) the gate closes, so a download that finishes late can never touch files in use.
     */
    private class BootGate {
        private var closed = false

        fun close() = synchronized(this) { closed = true }

        /** Runs [action] unless the game has already booted; returns whether it ran. */
        fun write(action: () -> Unit): Boolean {
            synchronized(this) {
                if (closed) return false
                action()
                return true
            }
        }
    }

    /**
     * Called on the main thread right before Dolphin starts booting [paths]. The game's RomM saves
     * are downloaded first, outside Dolphin's boot window: while Dolphin is booting, a destroyed
     * surface blocks the main thread until boot ends. Returns false when boot can go ahead now;
     * otherwise [resume] runs on the main thread once the saves are in place, or after 20 s.
     */
    @JvmStatic
    fun holdBoot(paths: Array<String>?, resume: () -> Unit): Boolean {
        val path = paths?.firstOrNull() ?: return false
        if (!RomMManager.prefs.hasCredentials) return false
        return when (holds.hold(path, resume)) {
            BootHolds.Hold.PROCEED -> false
            BootHolds.Hold.WAIT -> true
            BootHolds.Hold.START -> {
                RomMManager.scope.launch {
                    pullBeforeBoot(path)
                    holds.finished(path)?.let { withContext(Dispatchers.Main) { it() } }
                }
                true
            }
        }
    }

    private suspend fun pullBeforeBoot(path: String) {
        val gate = BootGate()
        val work = RomMManager.scope.async {
            if (RomMPaths.isRomMPath(path)) {
                if (RomMManager.ensureConnected()) RomMPaths.fileId(path)?.let { RomMNative.prefetchFile(it) }
                else toast(R.string.romm_stream_unavailable)
            }
            val target = resolve(path) ?: return@async
            markPending(target)
            runCatching { pull(target, gate) }.onFailure { report("Download", it) }
        }
        val finished = withTimeoutOrNull(PULL_TIMEOUT_MS) { work.await() } != null
        gate.close()
        if (!finished) Log.warning("[RomM] Save download timed out; booting with the device's saves")
    }

    /** Runs on the emulation thread after the game has stopped; uploads in the background. */
    @JvmStatic
    fun afterExit(paths: Array<String>?) {
        val path = paths?.firstOrNull() ?: return
        RomMManager.scope.launch {
            val target = resolve(path) ?: return@launch
            runCatching { push(target) }
                .onSuccess { clearPending(target) }
                .onFailure { report("Upload", it) }
        }
    }

    /** Uploads saves of games whose last session ended without an upload (killed, offline). */
    suspend fun catchUp() {
        for (target in readState().pending) {
            runCatching { push(target) }
                .onSuccess { clearPending(target) }
                .onFailure { Log.warning("[RomM] Catch-up upload for ${target.gameId} failed: ${it.message}") }
        }
    }

    fun pendingCount(): Int = readState().pending.size

    private fun resolve(path: String): SyncTarget? {
        val prefs = RomMManager.prefs
        if (prefs.credentials == null || (!prefs.syncSaves && !prefs.syncStates)) return null
        val game = runCatching { GameFileCacheManager.addOrGet(path) }.getOrNull() ?: return null
        val gameId = game.getGameId()
        if (gameId.isEmpty()) return null

        // A streamed game knows its ROM directly; any other game is matched by game ID.
        val file = RomMManager.fileForPath(path)
        val link = RomMManager.linkForGameId(gameId)
        val romId = file?.romId ?: link?.romId ?: return null
        val fileName = file?.filename ?: link?.fileName ?: gameId
        return SyncTarget(gameId, game.getPlatform(), romId, fileName.substringBeforeLast('.'))
    }

    private fun client(): RomMApiClient? = RomMManager.prefs.credentials?.let(::RomMApiClient)

    private fun userDir() = File(DirectoryInitialization.getUserDirectory())

    private fun saveRoot(target: SyncTarget): File = if (target.isGameCube) userDir() else File(userDir(), "Wii")

    private fun localSet(target: SyncTarget): List<SaveMember> =
        if (target.isGameCube) SaveSets.gameCubeMembers(userDir(), target.gameId)
        else SaveSets.wiiMembers(saveRoot(target), target.gameId, target.isWad)

    private fun allowed(target: SyncTarget): (String) -> Boolean {
        if (target.isGameCube) return SaveSets::isGameCubeMember
        val prefix = SaveSets.wiiDataPrefix(saveRoot(target), target.gameId, target.isWad)
        return { name -> prefix != null && SaveSets.isWiiMember(name, prefix) }
    }

    private fun stateFile(target: SyncTarget, slot: Int) =
        File(userDir(), "StateSaves/${target.gameId}.s%02d".format(slot))

    private fun pull(target: SyncTarget, gate: BootGate) {
        val api = client() ?: return
        val prefs = RomMManager.prefs

        if (prefs.syncSaves) {
            val members = localSet(target)
            val local = members.takeIf { it.isNotEmpty() }?.let { RomMHash.zipContents(SaveSets.readEntries(it)) }
            val remote = RemoteSelection.newestSave(api.listSaves(target.romId))
            val key = savesKey(target)
            when (SyncDecision.decide(local, remote?.contentHash, synced(key))) {
                SyncAction.DOWNLOAD -> {
                    val entries = SaveArchive.read(api.downloadSave(remote!!.id))
                    var applied = false
                    gate.write { applied = SaveSets.apply(saveRoot(target), members, entries, allowed(target)) }
                    if (applied) {
                        setSynced(key, RomMHash.zipContents(entries))
                        Log.info("[RomM] Restored ${target.gameId} saves from RomM")
                    } else {
                        Log.warning("[RomM] Didn't apply RomM save for ${target.gameId}")
                    }
                }
                SyncAction.NOTHING -> local?.let { setSynced(key, it) }
                SyncAction.CONFLICT -> toast(R.string.romm_save_conflict)
                SyncAction.UPLOAD -> Unit
            }
        }

        if (prefs.syncStates) {
            val remote = RemoteSelection.newestStatesBySlot(api.listStates(target.romId), target.gameId)
            for (slot in 1..STATE_SLOTS) {
                val file = stateFile(target, slot)
                val local = file.takeIf { it.isFile }?.let { RomMHash.file(it.readBytes()) }
                val asset = remote[slot]
                val key = stateKey(target, slot)
                when (SyncDecision.decide(local, asset?.contentHash, synced(key))) {
                    SyncAction.DOWNLOAD -> {
                        val bytes = api.downloadState(asset!!.id)
                        if (gate.write { writeAtomically(file, bytes) }) setSynced(key, RomMHash.file(bytes))
                    }
                    SyncAction.NOTHING -> local?.let { setSynced(key, it) }
                    else -> Unit
                }
            }
        }
    }

    private fun push(target: SyncTarget) {
        val api = client() ?: return
        val prefs = RomMManager.prefs
        var conflict = false

        if (prefs.syncSaves) {
            val entries = SaveSets.readEntries(localSet(target))
            val local = entries.takeIf { it.isNotEmpty() }?.let { RomMHash.zipContents(it) }
            val remote = RemoteSelection.newestSave(api.listSaves(target.romId))
            val key = savesKey(target)
            when (SyncDecision.decide(local, remote?.contentHash, synced(key))) {
                SyncAction.UPLOAD, SyncAction.CONFLICT -> {
                    conflict = conflict || (remote != null && synced(key) != remote.contentHash)
                    api.uploadSave(target.romId, "${target.baseName}.saves.zip", SaveArchive.write(entries))
                    setSynced(key, local!!)
                }
                SyncAction.NOTHING -> local?.let { setSynced(key, it) }
                SyncAction.DOWNLOAD -> Unit
            }
        }

        if (prefs.syncStates) {
            val remote = RemoteSelection.newestStatesBySlot(api.listStates(target.romId), target.gameId)
            for (slot in 1..STATE_SLOTS) {
                val file = stateFile(target, slot)
                if (!file.isFile) continue
                val bytes = file.readBytes()
                val local = RomMHash.file(bytes)
                val key = stateKey(target, slot)
                when (SyncDecision.decide(local, remote[slot]?.contentHash, synced(key))) {
                    SyncAction.UPLOAD, SyncAction.CONFLICT -> {
                        api.uploadState(target.romId, file.name, bytes)
                        setSynced(key, local)
                    }
                    SyncAction.NOTHING -> setSynced(key, local)
                    SyncAction.DOWNLOAD -> Unit
                }
            }
        }

        RomMManager.prefs.lastSyncStatus = "${target.gameId} synced ${now()}"
        if (conflict) toast(R.string.romm_save_conflict_kept_both)
    }

    private fun savesKey(target: SyncTarget) = "${target.romId}|saves"

    private fun stateKey(target: SyncTarget, slot: Int) = "${target.romId}|state|${target.gameId}|$slot"

    private fun stateFilePath() = File(RomMManager.rommDirectory(), "sync-state.json")

    private fun readState(): SyncStateFile = synchronized(lock) {
        runCatching { json.decodeFromString(SyncStateFile.serializer(), stateFilePath().readText()) }
            .getOrDefault(SyncStateFile())
    }

    private fun updateState(change: (SyncStateFile) -> SyncStateFile) = synchronized(lock) {
        val updated = change(readState())
        writeAtomically(stateFilePath(), json.encodeToString(SyncStateFile.serializer(), updated).toByteArray())
    }

    private fun synced(key: String): String? = readState().synced[key]

    private fun setSynced(key: String, hash: String) = updateState { it.copy(synced = it.synced + (key to hash)) }

    private fun markPending(target: SyncTarget) =
        updateState { state -> state.copy(pending = state.pending.filter { it.gameId != target.gameId } + target) }

    private fun clearPending(target: SyncTarget) =
        updateState { state -> state.copy(pending = state.pending.filter { it.gameId != target.gameId }) }

    private fun writeAtomically(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val partial = File(file.parentFile, ".${file.name}.romm-partial")
        partial.writeBytes(bytes)
        if (!partial.renameTo(file)) {
            partial.delete()
            throw java.io.IOException("Could not replace ${file.path}")
        }
    }

    private fun report(what: String, error: Throwable) {
        Log.error("[RomM] $what of saves failed: ${error.message}")
        RomMManager.prefs.lastSyncStatus = "$what failed ${now()}: ${error.message}"
        toast(R.string.romm_sync_failed)
    }

    private fun now(): String = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))

    private fun toast(message: Int) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(DolphinApplication.getAppContext(), message, Toast.LENGTH_LONG).show()
        }
    }
}
