// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm.sync

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.fragment.app.FragmentManager
import kotlinx.coroutines.CompletableDeferred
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
import java.util.concurrent.ConcurrentHashMap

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
    /** RomM versions the player turned down in the save picker, by the same keys as [synced]. */
    val declined: Map<String, String> = emptyMap(),
)

/** A screen the save picker can be shown on; null while there is none. */
fun interface SavePickerHost {
    fun fragmentManager(): FragmentManager?
}

/**
 * Moves a game's in-game saves and save states between the device and RomM: down before the game
 * boots, up after it exits. Nothing here ever stops a game from booting.
 */
object RomMSaveSync {
    private const val PULL_TIMEOUT_MS = 20_000L
    private const val STATE_SLOTS = 10
    private const val HOLD_FRESH_MS = 60_000L
    private const val PICKER_TAG = "romm-save-picker"
    private const val MENU_REQUEST = "menu:"

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val holds = BootHolds(System::currentTimeMillis, HOLD_FRESH_MS)

    /** RomM's lists for a game and what the picker offers from them (null: nothing to ask). */
    private class Prepared(
        val target: SyncTarget,
        val offer: SaveOffer?,
        val saves: List<RemoteAsset>,
        val states: List<RemoteAsset>,
    )

    private class PickerRequest(val offer: SaveOffer, val answer: CompletableDeferred<SaveSelection?>)

    // Keyed by request: the game's path before boot, MENU_REQUEST + path from the menu. Answers find
    // their request by key, so a picker recreated with its screen still reaches it.
    private val requests = ConcurrentHashMap<String, PickerRequest>()
    private val hosts = ConcurrentHashMap<String, SavePickerHost>()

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
     * are looked up first, outside Dolphin's boot window: while Dolphin is booting, a destroyed
     * surface blocks the main thread until boot ends. When RomM has saves the device hasn't seen,
     * the player picks what to use, on [host]. Returns false when boot can go ahead now; otherwise
     * [resume] runs on the main thread once the saves are in place, or after the time limits.
     */
    @JvmStatic
    fun holdBoot(paths: Array<String>?, host: SavePickerHost, resume: () -> Unit): Boolean {
        val path = paths?.firstOrNull() ?: return false
        if (!RomMManager.prefs.hasCredentials) return false
        return when (holds.hold(path, resume)) {
            BootHolds.Hold.PROCEED -> false
            BootHolds.Hold.WAIT -> {
                hosts[path] = host
                show(path)
                true
            }
            BootHolds.Hold.START -> {
                hosts[path] = host
                RomMManager.scope.launch {
                    pullBeforeBoot(path)
                    hosts.remove(path)
                    holds.finished(path)?.let { withContext(Dispatchers.Main) { it() } }
                }
                true
            }
        }
    }

    /** The picker's answer for [requestKey]; null when it was cancelled. */
    fun answer(requestKey: String, selection: SaveSelection?) {
        requests.remove(requestKey)?.answer?.complete(selection)
    }

    /** Whether the game's long-press menu offers the save picker. */
    fun canPick(path: String, gameId: String): Boolean {
        val prefs = RomMManager.prefs
        return prefs.hasCredentials && (prefs.syncSaves || prefs.syncStates) &&
            (RomMManager.fileForPath(path) != null || RomMManager.linkForGameId(gameId) != null)
    }

    /** Opens the save picker from the game's long-press menu, listing everything RomM has. */
    fun openPicker(path: String, host: SavePickerHost) {
        val key = MENU_REQUEST + path
        hosts[key] = host
        if (requests.containsKey(key)) {
            show(key)
            return
        }
        toast(R.string.romm_saves_checking)
        RomMManager.scope.launch {
            val prepared = runCatching { resolve(path)?.let { prepare(path, it, anytime = true) } }
                .onFailure { report("Download", it) }.getOrNull() ?: return@launch
            val offer = prepared.offer ?: return@launch toast(R.string.romm_saves_nothing)
            val selection = ask(key, offer)
            hosts.remove(key)
            if (selection == null) return@launch
            runCatching { apply(prepared, selection, BootGate()) }
                .onSuccess { toast(R.string.romm_saves_applied) }
                .onFailure { report("Download", it) }
        }
    }

    private suspend fun pullBeforeBoot(path: String) {
        val gate = BootGate()
        val work = RomMManager.scope.async {
            if (RomMPaths.isRomMPath(path)) {
                if (RomMManager.ensureConnected()) RomMPaths.fileId(path)?.let { RomMNative.prefetchFile(it) }
                else toast(R.string.romm_stream_unavailable)
            }
            val target = resolve(path) ?: return@async null
            markPending(target)
            runCatching {
                val prepared = prepare(path, target, anytime = false)
                if (prepared.offer == null) null.also { pullAutomatically(prepared, gate) } else prepared
            }.onFailure { report("Download", it) }.getOrNull()
        }
        var asking: Prepared? = null
        val looked = withTimeoutOrNull(PULL_TIMEOUT_MS) { asking = work.await() } != null
        val offered = asking
        val offer = offered?.offer
        if (looked && offered != null && offer != null) {
            // Time spent in the picker doesn't count against the limit.
            val selection = ask(path, offer) ?: SaveSelection.NONE
            val applying = RomMManager.scope.async {
                runCatching { apply(offered, selection, gate) }.onFailure { report("Download", it) }
            }
            if (withTimeoutOrNull(PULL_TIMEOUT_MS) { applying.await() } == null) {
                Log.warning("[RomM] Applying the chosen saves timed out; booting with the device's saves")
            }
        }
        gate.close()
        if (!looked) Log.warning("[RomM] Save download timed out; booting with the device's saves")
    }

    private suspend fun ask(key: String, offer: SaveOffer): SaveSelection? {
        val request = PickerRequest(offer, CompletableDeferred())
        requests[key] = request
        withContext(Dispatchers.Main) { show(key) }
        return request.answer.await()
    }

    /** Shows [key]'s picker on its host's screen, unless there's no screen or it's already up. */
    private fun show(key: String) {
        val request = requests[key] ?: return
        val manager = hosts[key]?.fragmentManager() ?: return
        if (manager.isStateSaved || manager.isDestroyed || manager.findFragmentByTag(PICKER_TAG) != null) return
        RomMSavePickerDialog.newInstance(key, request.offer).show(manager, PICKER_TAG)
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

    private fun localSaveHash(target: SyncTarget): String? =
        SaveSets.readEntries(localSet(target)).takeIf { it.isNotEmpty() }?.let { RomMHash.zipContents(it) }

    private fun localStateHash(target: SyncTarget, slot: Int): String? =
        stateFile(target, slot).takeIf { it.isFile }?.let { RomMHash.file(it.readBytes()) }

    /** RomM's lists for the game, and what the picker would offer from them. */
    private fun prepare(path: String, target: SyncTarget, anytime: Boolean): Prepared {
        val api = client() ?: error("Not signed in to RomM")
        val prefs = RomMManager.prefs
        val saves = if (prefs.syncSaves) RemoteSelection.savesNewestFirst(api.listSaves(target.romId)) else emptyList()
        val states = if (prefs.syncStates) api.listStates(target.romId) else emptyList()
        val save = SetStatus(
            if (prefs.syncSaves) localSaveHash(target) else null, synced(savesKey(target)), declined(savesKey(target)),
        )
        val slots = if (!prefs.syncStates) emptyMap() else (1..STATE_SLOTS).associateWith { slot ->
            val key = stateKey(target, slot)
            SetStatus(localStateHash(target, slot), synced(key), declined(key))
        }
        val title = runCatching { GameFileCacheManager.addOrGet(path).getTitle(GameFileCacheManager.getTitleDatabase()) }.getOrNull() ?: target.gameId
        val newestStates = RemoteSelection.newestStatesBySlot(states, target.gameId)
        return Prepared(target, SavePicker.offer(title, anytime, save, saves, slots, newestStates), saves, states)
    }

    /**
     * Carries out the player's choice. From the menu, only sections where a RomM version replaces the
     * device's copy change anything.
     */
    private fun apply(prepared: Prepared, selection: SaveSelection, gate: BootGate) {
        val api = client() ?: return
        val target = prepared.target
        val offer = prepared.offer ?: return

        if (offer.saves.isNotEmpty()) {
            val members = localSet(target)
            val entries = SaveSets.readEntries(members)
            val localHash = entries.takeIf { it.isNotEmpty() }?.let { RomMHash.zipContents(it) }
            val chosen = selection.saveId?.let { id -> prepared.saves.firstOrNull { it.id == id } }
            val plan = SavePicker.plan(chosen, localHash, prepared.saves)
            val download = plan.download
            if (!offer.anytime || download != null) {
                if (plan.uploadLocalFirst) {
                    api.uploadSave(target.romId, "${target.baseName}.saves.zip", SaveArchive.write(entries))
                }
                if (download == null) {
                    record(savesKey(target), plan, null)
                } else {
                    val incoming = SaveArchive.read(api.downloadSave(download.id))
                    var applied = false
                    gate.write { applied = SaveSets.apply(saveRoot(target), members, incoming, allowed(target)) }
                    if (applied) {
                        record(savesKey(target), plan, RomMHash.zipContents(incoming))
                        Log.info("[RomM] Restored ${target.gameId} saves from RomM")
                    } else {
                        Log.warning("[RomM] Didn't apply RomM save for ${target.gameId}")
                    }
                }
            }
        }

        for (state in offer.states) {
            val versions = RemoteSelection.statesInSlot(prepared.states, target.gameId, state.slot)
            val chosen = if (state.slot in selection.stateSlots) versions.firstOrNull { it.id == state.version.id } else null
            val file = stateFile(target, state.slot)
            val bytes = file.takeIf { it.isFile }?.readBytes()
            val plan = SavePicker.plan(chosen, bytes?.let { RomMHash.file(it) }, versions)
            val download = plan.download
            if (offer.anytime && download == null) continue
            if (plan.uploadLocalFirst && bytes != null) api.uploadState(target.romId, file.name, bytes)
            if (download == null) {
                record(stateKey(target, state.slot), plan, null)
            } else {
                val incoming = api.downloadState(download.id)
                if (gate.write { writeAtomically(file, incoming) }) {
                    record(stateKey(target, state.slot), plan, RomMHash.file(incoming))
                }
            }
        }
        RomMManager.prefs.lastSyncStatus = "${target.gameId} synced ${now()}"
    }

    private fun record(key: String, plan: ChoicePlan, downloaded: String?) = updateState { state ->
        val synced = plan.syncedAfter ?: downloaded
        state.copy(
            synced = if (synced != null) state.synced + (key to synced) else state.synced,
            declined = plan.declined?.let { state.declined + (key to it) } ?: (state.declined - key),
        )
    }

    private fun turnedDown(key: String, remote: RemoteAsset?): Boolean =
        remote?.contentHash != null && remote.contentHash == declined(key)

    /** Today's automatic pull, for when there's nothing to ask; never takes a turned-down version. */
    private fun pullAutomatically(prepared: Prepared, gate: BootGate) {
        val target = prepared.target
        val api = client() ?: return
        val prefs = RomMManager.prefs

        if (prefs.syncSaves) {
            val members = localSet(target)
            val local = members.takeIf { it.isNotEmpty() }?.let { RomMHash.zipContents(SaveSets.readEntries(it)) }
            val remote = prepared.saves.firstOrNull()
            val key = savesKey(target)
            when (SyncDecision.decide(local, remote?.contentHash, synced(key))) {
                SyncAction.DOWNLOAD -> if (!turnedDown(key, remote)) {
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
            val remote = RemoteSelection.newestStatesBySlot(prepared.states, target.gameId)
            for (slot in 1..STATE_SLOTS) {
                val file = stateFile(target, slot)
                val local = file.takeIf { it.isFile }?.let { RomMHash.file(it.readBytes()) }
                val asset = remote[slot]
                val key = stateKey(target, slot)
                when (SyncDecision.decide(local, asset?.contentHash, synced(key))) {
                    SyncAction.DOWNLOAD -> if (!turnedDown(key, asset)) {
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

    private fun declined(key: String): String? = readState().declined[key]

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
