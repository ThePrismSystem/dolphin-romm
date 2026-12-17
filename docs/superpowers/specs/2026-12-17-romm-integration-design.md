# Dolphin RomM fork: design

Date: 2026-12-17. Status: approved approach (native reader), remaining calls made by the builder while the owner was away; each is marked **[call]**.

## Intent

The owner plays on an AYN Thor (Android, 16 GB RAM) and keeps hundreds of GameCube and Wii games in a self-hosted RomM library that will not fit on the device. Two needs:

1. Play any RomM game without copying it to the device first, by streaming it through [RomM-On-Demand](https://github.com/joonboi/RomM-On-Demand).
2. Get every Dolphin save off the device into RomM automatically. Stock Dolphin's save folder cannot be backed up by Syncthing without root, so save sync is essential, for in-game saves and save states.

The fork is not going upstream. Pulling new Dolphin code must stay cheap.

## Goals

- RomM GameCube/Wii games appear in Dolphin's normal game grid next to on-device games and stream when launched.
- If an on-device game is the same game as a RomM one (same game ID, revision and disc number), only the local copy is shown.
- Saves and save states sync with RomM for every game Dolphin runs whose game ID matches a game in the RomM library, however it was launched (in-app grid, Cocoon, any other launcher).
- Separate application ID so it installs beside official Dolphin; launchers such as Cocoon point at it and launch on-device files exactly as with stock Dolphin.

## Non-goals (v1)

- Search in the game grid (wanted later).
- Download-for-offline / keeping a RomM game on the device.
- Streaming inside Cocoon (separate project).
- Desktop builds, x86_64 and 32-bit Android.
- A user-chosen data folder (DolphinCS-style).

## Anti-goals

- Sync must never block or break playing a game. Network errors, a down server or a malformed answer end in "nothing synced, play anyway".
- Never lose a save: when the device and RomM both changed, keep both.
- No upstream-file churn: no reformatting, moving or renaming upstream code; new behaviour lives in new files behind small hooks.

## Approaches considered

| Approach | Trade-off | Outcome |
|---|---|---|
| Expose RomM as an Android storage location (proxy file descriptors), no core changes | Least core diff, but every read takes a kernel round trip; RomM-On-Demand's own app can already mount RomM as storage, so the fork adds little | Rejected by owner: the point of integrating is speed |
| **Native reader in Dolphin's core** | Fastest (in-process reads), more core touch points | **Chosen.** Diff kept small with one generic hook (below) |
| Download whole game before launch | Robust and simple, but minutes of waiting and GBs of storage per game | Rejected; may return as "keep on device" |

The owner also chose to skip a throughput spike: RomM-On-Demand is already validated on Android hardware for games of this size.

## Architecture

```
Kotlin UI / launch path ──JNI──► RomM glue (Source/Android/jni/RomM) ──C API──► libromm.so (RomM-On-Demand)
                                     │ registers "romm://" scheme
Dolphin core (DiscIO, Boot, GameFile) ──► File::DirectIOFile / File::FileInfo ──► Common/VirtualFile registry
```

### 1. Generic virtual-file hook in Common (upstream files touched: DirectIOFile.h/.cpp, FileUtil.cpp, CMakeLists)

- New `Common/VirtualFile.h/.cpp`: a process-wide registry mapping a path prefix to an opener (`path -> shared_ptr<VirtualFile>`) and a stat function (`path -> optional<size>`). `VirtualFile` is read-only, random access, thread safe: `ReadAt(offset, out, size)`, `GetSize()`.
- `DirectIOFile` holds an optional `shared_ptr<VirtualFile>`. `Open` diverts virtual paths (read-only; write access fails), and `OffsetRead`, `GetSize`, `IsOpen`, `Close`, `Flush`, `Swap`, `Duplicate` branch on it. Copies share the source, which is safe because sources are thread safe.
- `FileInfo` (behind `File::Exists/GetSize/IsFile`) answers virtual paths from the stat function.
- Every disc format reader (ISO, RVZ, WIA, WBFS, CISO, GCZ, TGC) already reads through `DirectIOFile`, so all of them stream with no DiscIO changes. Common knows nothing about RomM.

### 2. RomM glue (new: `Source/Android/jni/RomM/`)

- Owns the single `romm_engine_t` (state directory `<Dolphin user dir>/RomM/engine`, platforms `["ngc","wii"]`).
- Path format **[call]**: `romm://<file_id>/<file name>`. The real file name keeps the extension Dolphin's scanner filters on; the id is the RomM-On-Demand catalog file id.
- File sizes come from the catalog listing, cached in the glue so `File::Exists/GetSize` work without opening a handle.
- `VirtualFile` implementation: one engine handle per open; `ReadAt` loops `romm_engine_read_at` until the request is filled (the engine may return short reads); closes the handle on destruction.
- JNI surface for Kotlin: set CA bundle, probe protocol, configure session, connect/disconnect, refresh catalog, list files (JSON), get/set settings, stats.

### 3. libromm.so (new: `Externals/RomM-On-Demand` submodule, `Source/Android/romm/build-libromm.sh`)

- Submodule pinned to a commit; build script mirrors upstream's Android reference build (vcpkg at upstream's pinned revision, OpenSSL + curl + SQLite + nlohmann-json, API 26, `c++_static`), output staged in `Source/Android/romm/sdk` (git-ignored). Kept as its own shared library so its curl/OpenSSL never meet Dolphin's curl/mbedTLS; it exports only `romm_*`.
- **[call]** The APK becomes arm64-v8a only (RomM-On-Demand supports Android arm64 only) and `minSdk` rises from 24 to 26 to match the engine's API level.

### 4. Kotlin (new package `org.dolphinemu.dolphinemu.romm`)

- `RomMManager`: creates the engine on app start, supplies the system + user CA certificates as PEM, connects in the background with stored credentials, exposes the library's `romm://` paths, persists the last known path list so RomM games survive offline starts without being rescanned, triggers a game-list rescan after connecting.
- `RomMSettingsActivity`: server URL, username, password, "allow insecure HTTP" (only offered when the probe says HTTPS is unavailable), connect/disconnect, refresh library, RAM cache size, sync on/off for saves and states, "sync all now", last sync status. **[call]** Its own screen reached from one main-menu item rather than a section in Dolphin's settings framework, to keep upstream settings files untouched.
- `RomMSaveSync`: see below.

### 5. Hooks into upstream Kotlin (each a few lines, marked `// RomM:`)

- `GameFileCache.getAllGamePaths`: append RomM paths.
- `GameFileCacheManager.updateGameFileArray`: drop RomM entries whose game ID + revision + disc number match a local game.
- Emulation launch path: pull saves before boot (with timeout), push after the emulation activity finishes.
- Main menu: "RomM" item. `DolphinApplication`: initialise `RomMManager`.
- `build.gradle.kts`: application id, app name, ABI filter, minSdk, packaging libromm.

### Credentials

- **[call]** One login: RomM-On-Demand authenticates with HTTP Basic, and the save-sync REST calls reuse the same username/password (Basic, verified on RomM 5.5.2). The password is stored encrypted with an Android Keystore AES-GCM key and handed to the engine as session credentials on each start. RomM's client-token pairing flow is a possible later addition for users who don't want to store a password.

## Save sync

### Matching a game to RomM

Dolphin files saves by game ID (e.g. `GALE01`). The RomM entries in Dolphin's game cache give game ID → RomM rom id (via `romm://<file_id>` → catalog `rom_id`), including entries hidden as duplicates. A game launched from any launcher syncs when its game ID is in that map; otherwise nothing syncs (same rule as RomM's desktop app). **[call]**

### What travels (emulator field `dolphin`, compatible names where RomM has conventions)

| Kind | Local files | Sent to RomM as |
|---|---|---|
| Wii in-game save | everything under `Wii/title/<type>/<title id low, hex>/data/` | one zip, members relative to the NAND root (`title/00010000/xxxxxxxx/data/...`), file `<rom file stem>.saves.zip`, a RomM **save** in slot `autosave` |
| GameCube in-game save | this game's `.gci` files in `GC/<USA|EUR|JAP>/Card A|B/` (GCI folder mode, Dolphin's default), selected by the game and maker code in each GCI header | one zip, members `GC/<region>/Card A/<file>.gci`, same naming, a RomM **save** in slot `autosave` |
| Save states | `StateSaves/<GAMEID>.s01`–`.s10` | each file as a RomM **state**, name unchanged |

**[call]** GameCube saves travel as a per-game set rather than through RomM's per-user memory-card library that RomM's own streaming and desktop app use; that merge machinery is large and is a follow-up. RomM's desktop app (AGPL) is used as a behavioural reference only; no code is ported.

### When

- **Pull** before boot, with a timeout (default 20 s), then boot regardless. The pull runs before `EmulationFragment` calls `SetIsBooting`, not on the emulation thread: once Dolphin is booting, a destroyed surface (Home, screen off, rotation) makes the main thread wait for boot to finish, so a pull inside that window freezes the UI. While the pull runs the core is uninitialized, so `saveTemporaryState` is skipped and a recreated fragment only restores a temporary state that actually exists.
- **Push** after emulation ends.
- **Catch-up**: a game is marked dirty at launch and cleared after a successful push. On app start, dirty games are pushed (covers Cocoon force-quitting Dolphin, crashes and offline sessions).

### How RomM stores them (verified against RomM 5.5.2)

- HTTP Basic works on `/api/saves` and `/api/states` (no CSRF token needed for Basic).
- `POST /api/saves?rom_id=&emulator=dolphin&slot=autosave` (multipart `saveFile`) adds a **version** to the slot; RomM keeps the history and doesn't store content the slot already holds. It stamps the stored file name (`<name>.saves [stamp].zip`).
- `POST /api/states?rom_id=&emulator=dolphin` (multipart `stateFile`) keeps the file name; uploading the same name replaces that state.
- Every save/state carries `content_hash`: md5 of the bytes, or for a zip, md5 of the sorted `name:md5(entry)` lines (RomM's `hash_zip_contents`). The app computes the same hash, so it can tell whether the device and RomM hold the same content without downloading anything.

### Conflicts and the ledger

A ledger (`<user dir>/RomM/sync-state.json`) records, per ROM and unit (the save set, each state slot), the content hash both sides last agreed on, plus the games whose last session hasn't been uploaded yet.

- Same hash on both sides → nothing to do.
- Only RomM changed since the last agreement (or the device has nothing) → download and apply.
- Only the device changed (or RomM has nothing) → upload.
- Both changed → the device's copy boots and is uploaded as a new version; RomM's previous one stays in the slot history. The user gets a toast. **[call]**
- Downloads are applied before boot through a gate that closes when the game boots or the 20 s pull timeout passes, so a late download can't touch files in use.

## Testing

- C++: unit tests for the virtual-file registry and `DirectIOFile`/`FileInfo` with a fake scheme (Dolphin's gtest suite).
- Kotlin: JVM unit tests for pure logic (path parsing, duplicate filtering, GCI selection, ledger decisions, zip member naming).
- Integration: a local RomM (Docker) to exercise the REST calls and streaming end to end where possible; final check on device by the owner.

## Upstream merges

- Track upstream `master` by merging (never rebasing the public branch). Fetch by URL; the clone has no `upstream` remote on purpose.
- Fork-owned files are all new paths; upstream files carry small hunks marked `RomM:` so conflicts are easy to spot.
- Follow-up: a scheduled GitHub Action (modelled on DolphinCS's) that merges new upstream release tags into a branch and opens a PR on the fork, plus CI that builds the APK.

## Left to the builder / follow-ups

- RomM memory-card library compatibility for GameCube saves.
- Grid search; cloud badge on RomM entries; "keep on device".
- Release signing and CI.
