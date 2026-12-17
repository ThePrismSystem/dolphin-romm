# RomM Save Picker Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let the player pick which RomM in-game save and save states to use, before boot and from the game's long-press menu.

**Architecture:** Pure decision logic (`SavePicker` in `RomMSyncLogic.kt`) decides whether to offer a picker and what each choice does; `RomMSaveSync` fetches RomM's lists, asks through a fork-owned dialog, then applies the plan with the existing download, upload and boot-gate code.

**Tech Stack:** Kotlin, kotlinx.serialization, AndroidX DialogFragment, JUnit 4 (`./gradlew testDebugUnitTest`).

**Spec:** `docs/superpowers/specs/2026-12-17-romm-save-picker-design.md`

## Global Constraints

- Lookups before boot keep the 20-second limit (`PULL_TIMEOUT_MS`); time in the picker doesn't count. Applying a choice gets its own 20-second limit.
- At most 20 RomM versions listed (`SavePicker.MAX_VERSIONS = 20`).
- Only Dolphin assets (`RemoteSelection.EMULATOR`) are offered.
- Upstream files get marked one-line changes only: `EmulationFragment.kt` (existing RomM block), `GamePropertiesDialog.kt`.
- Copy: buttons "Use selected" / "Start without" (boot) and "Use selected" / "Cancel" (menu); menu item "RomM saves"; state note "States made by another Dolphin version may not load."

## Review Focus

- A RomM save with no `content_hash`: still offered on an empty Thor, never treated as new otherwise (Task 1 test `aRemoteSaveWithoutHashIsOfferedOnlyToAnEmptyThor`).
- Back button on the boot picker: same as "Start without", so the game still boots (Task 3, manual check).
- Activity recreated while the picker is up: the dialog comes back and its answer still reaches the waiting boot (Task 2 keys answers by request, not by callback).
- Choosing the version already on the Thor: no download, no upload (Task 1 test `choosingWhatTheThorHasDownloadsNothing`).
- The player turned a version down, then a newer one arrives: the picker shows again (Task 1 test `aNewerVersionAfterADeclineIsOfferedAgain`).

---

### Task 1: Picker decisions

**Files:**
- Modify: `Source/Android/app/src/main/java/org/dolphinemu/dolphinemu/romm/sync/RomMSyncLogic.kt`
- Test: `Source/Android/app/src/test/java/org/dolphinemu/dolphinemu/romm/sync/SavePickerTest.kt`

**Interfaces:**
- Produces:
  - `RemoteAsset.sizeBytes: Long?` (`@SerialName("file_size_bytes")`, default null).
  - `RemoteSelection.savesNewestFirst(saves: List<RemoteAsset>): List<RemoteAsset>` and `RemoteSelection.statesInSlot(states: List<RemoteAsset>, gameId: String, slot: Int): List<RemoteAsset>` (Dolphin only, newest first).
  - `data class SetStatus(val local: String?, val synced: String?, val declined: String?)`
  - `@Serializable data class OfferedVersion(val id: Long, val updatedAt: String?, val sizeBytes: Long?, val onThor: Boolean)`
  - `@Serializable data class OfferedState(val slot: Int, val version: OfferedVersion, val thorHasState: Boolean)`
  - `@Serializable data class SaveOffer(val title: String, val anytime: Boolean, val saves: List<OfferedVersion>, val thorHasSave: Boolean, val preselectedSave: Long?, val states: List<OfferedState>, val statesChecked: Boolean)`
  - `@Serializable data class SaveSelection(val saveId: Long?, val stateSlots: Set<Int>)`; `SaveSelection.NONE = SaveSelection(null, emptySet())`.
  - `data class ChoicePlan(val uploadLocalFirst: Boolean, val download: RemoteAsset?, val syncedAfter: String?, val declined: String?)`
  - `object SavePicker { const val MAX_VERSIONS = 20; fun offer(title: String, anytime: Boolean, save: SetStatus, saves: List<RemoteAsset>, states: Map<Int, SetStatus>, newestStates: Map<Int, RemoteAsset>): SaveOffer?; fun plan(chosen: RemoteAsset?, localHash: String?, remote: List<RemoteAsset>): ChoicePlan }`

Rules `offer` must follow (boot mode, `anytime = false`): a remote hash is new when non-null and different from local, synced and declined. When the Thor has no save and no states, a remote item is wanted unless its hash equals declined. Return null when neither the newest save nor any slot is new or wanted. The save section lists `saves` newest first (max 20) only when the newest save is new or wanted, preselecting the newest; states list only new or wanted slots, checked. Anytime mode lists every version and every slot, states unchecked, and preselects the version whose hash is local, else null when the Thor has a save, else the newest; it returns null only when RomM has nothing.

Rules `plan` must follow: with `chosen`, upload first when the Thor has a copy that is neither `chosen` nor any `remote` hash; download unless `chosen`'s hash is the local hash; `syncedAfter` = the local hash if uploaded first, else the newest remote hash; `declined = null`. Without `chosen`: no transfers; if the Thor has a copy, `syncedAfter` = newest remote hash, else `declined` = newest remote hash.

- [ ] **Step 1: Write failing tests** (one `@Test` each, using `RemoteAsset(id, "x.saves.zip", "dolphin", null, hash, "2026-12-17T1$id:00:00Z")` helpers):
  - `nothingNewMeansNoPicker`: local == remote newest → `offer(...)` is null.
  - `aSaveFromAnotherDeviceIsOffered`: local "a", synced "a", remote newest "b" → offer non-null, `saves.first().id` is b's id, `preselectedSave` is b's id.
  - `theThorsOwnUploadIsNotNew`: local "c", synced "b", remote "b" → null.
  - `anEmptyThorIsOfferedEverything`: local null everywhere, remote save "b" and slot 3 "s" → save section and slot 3 offered, `statesChecked` true.
  - `aDeclinedVersionIsNotOfferedAgain`: declined "b", remote "b" → null.
  - `aNewerVersionAfterADeclineIsOfferedAgain`: declined "b", remote newest "c" → offered.
  - `aRemoteSaveWithoutHashIsOfferedOnlyToAnEmptyThor`.
  - `onlyNewStateSlotsAreListed`: slot 1 same, slot 2 new → `states.map { it.slot } == listOf(2)`, save section empty.
  - `atMostTwentyVersionsAreListed`: 25 remote saves → 20, newest first.
  - `anytimeListsEverythingAndPreselectsTheThorsVersion`.
  - `pickingAnOlderVersionUploadsTheThorsUnsavedCopyFirst`: chosen "a", local "x" (not on RomM), remote ["b" newest, "a"] → upload true, download a, syncedAfter "x".
  - `pickingAVersionRomMAlreadyHasSkipsTheUpload`: local "b" in remote → upload false, syncedAfter = newest hash.
  - `choosingWhatTheThorHasDownloadsNothing`.
  - `keepingTheThorsCopyMakesItUploadOnExit`: chosen null, local "x" → syncedAfter = newest hash, declined null.
  - `turningDownWithNothingOnTheThorDeclinesTheNewest`.
- [ ] **Step 2: Run** `./gradlew testDebugUnitTest --tests 'org.dolphinemu.dolphinemu.romm.sync.SavePickerTest'` from `Source/Android`. Expected: compilation failure (types missing).
- [ ] **Step 3: Implement** the interfaces above in `RomMSyncLogic.kt`.
- [ ] **Step 4: Run** the same command. Expected: all pass; then the whole `org.dolphinemu.dolphinemu.romm.*` suite passes.
- [ ] **Step 5: Commit** `feat(romm): decide when to offer RomM saves and what a choice does`.

### Task 2: Ask before boot and apply the choice

**Files:**
- Modify: `Source/Android/app/src/main/java/org/dolphinemu/dolphinemu/romm/sync/RomMSaveSync.kt`
- Modify: `Source/Android/app/src/test/java/org/dolphinemu/dolphinemu/romm/sync/RomMApiClientIntegrationTest.kt` (size field)

**Interfaces:**
- Consumes: Task 1.
- Produces:
  - `fun interface SavePickerHost { fun fragmentManager(): androidx.fragment.app.FragmentManager? }`
  - `RomMSaveSync.holdBoot(paths: Array<String>?, host: SavePickerHost, resume: () -> Unit): Boolean`
  - `RomMSaveSync.answer(requestKey: String, selection: SaveSelection?)` — called by the dialog; null means cancelled.
  - `RomMSaveSync.canPick(path: String): Boolean` and `RomMSaveSync.openPicker(path: String, host: SavePickerHost)` for the menu.
  - `SyncStateFile.declined: Map<String, String>` (same keys as `synced`).

Flow: the pre-boot lookup (connect, prefetch, resolve, list saves and states, build `SetStatus`es, `SavePicker.offer`) runs under `PULL_TIMEOUT_MS`. No offer: today's pull, except a DOWNLOAD whose remote hash equals the declined hash is skipped. An offer: register a `CompletableDeferred<SaveSelection?>` under request key = path, show the dialog through the host (tag `romm-save-picker`; re-show on a later `holdBoot` WAIT if that host's manager lacks the tag), await, map null to `SaveSelection.NONE`, then apply each section with `SavePicker.plan` under a second 20-second limit through the `BootGate`, writing `synced`/`declined` from the plan. Menu requests use key `menu:<path>`, skip plans for untouched sections, apply without a gate, and toast the result.

- [ ] **Step 1: Write failing assertion** in the existing integration test that uploads a save: the listed save's `sizeBytes` equals the uploaded byte count. Run `./gradlew testDebugUnitTest --tests '*RomMApiClientIntegrationTest*'` with the devtest server env; expected FAIL (field missing) — Task 1 adds the field, so run this before Task 1's commit or confirm it passes after.
- [ ] **Step 2: Implement** the flow above; keep `pullBeforeBoot`'s connect and prefetch lines as they are.
- [ ] **Step 3: Run** the RomM unit suite and the integration test. Expected: pass.
- [ ] **Step 4: Commit** `feat(romm): ask which RomM saves to use before boot`.

### Task 3: Picker dialog and entry points

**Files:**
- Create: `Source/Android/app/src/main/java/org/dolphinemu/dolphinemu/romm/sync/RomMSavePickerDialog.kt`
- Create: `Source/Android/app/src/main/res/layout/dialog_romm_save_picker.xml`
- Modify: `Source/Android/app/src/main/res/values/romm_strings.xml`
- Modify: `Source/Android/app/src/main/java/org/dolphinemu/dolphinemu/fragments/EmulationFragment.kt` (RomM block)
- Modify: `Source/Android/app/src/main/java/org/dolphinemu/dolphinemu/dialogs/GamePropertiesDialog.kt`

**Interfaces:**
- Consumes: `SaveOffer`, `SaveSelection`, `RomMSaveSync.answer`, `RomMSaveSync.canPick`, `RomMSaveSync.openPicker`, `SavePickerHost`.
- Produces: `RomMSavePickerDialog.newInstance(requestKey: String, offer: SaveOffer): RomMSavePickerDialog` (offer travels as JSON in arguments).

Dialog: title = game title; "In-game save" header with a `RadioGroup` (versions as "date · size", "(on the Thor)" suffix when `onThor`, plus "Keep the Thor's save" when `thorHasSave` else "No save"); "Save states" header with one `CheckBox` per slot ("Slot N · date") and the version note. Dates from `updatedAt` in local time (`FormatStyle.MEDIUM` date, `SHORT` time); sizes via `Formatter.formatShortFileSize`. Back button answers null. Menu mode confirms before replacing a Thor save or state.

- [ ] **Step 1: Build** `./gradlew assembleDebug`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 2: Check on the Thor:** long-press Kirby Air Ride → "RomM saves" shows Kirby's version marked "(on the Thor)"; D-pad moves between rows; Cancel changes nothing (`sync-state.json` unchanged).
- [ ] **Step 3: Commit** `feat(romm): add the RomM save picker dialog`.
