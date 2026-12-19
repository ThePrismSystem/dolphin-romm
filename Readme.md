# Dolphin RomM

Dolphin RomM is an unofficial Android fork of [Dolphin](https://github.com/dolphin-emu/dolphin), the GameCube and Wii emulator. It plays GameCube and Wii games straight from a [RomM](https://github.com/rommapp/romm) server and keeps their saves in sync with it. It is not affiliated with the Dolphin Emulator project or with RomM.

Only the Android app is changed. Everything else is upstream Dolphin.

## What's different

- Sign in to a RomM server and its GameCube and Wii games show up in the game grid next to the games on the device. A game you also have on the device is listed once, as the local copy.
- Games are streamed from the server as Dolphin reads them, so nothing has to be downloaded before a game starts. The streaming comes from [RomM-On-Demand](https://github.com/joonboi/RomM-On-Demand), built in as a submodule from [our fork](https://github.com/ThePrismSystem/RomM-On-Demand). Streamed data is kept in RAM (2 GB by default) and in a storage cache on internal storage or an SD card (4 GB by default), so a game doesn't download the same parts twice. A game that fits in the storage cache is downloaded whole while you play. All three can be changed on the RomM screen.
- The app keeps the order in which a game reads its data at the start as a private note of the game in RomM (tag `read-order`), so its first start on another device loads faster. It adds the note after 150 seconds of play if the game has none for these files.
- In-game saves and save states download from RomM right before a game boots and upload after you exit it. That covers every game in your RomM library, including copies on the device and games started from another launcher. A failed upload is retried the next time the app opens. If a save changed in both places, the device's copy wins and RomM keeps the other one in the save's history.
- Cover art comes from your RomM server and downloads in the background. Games without a cover in RomM get one from GameTDB, as in Dolphin.
- Search filters every tab by title or game ID. A row of letters under the tabs jumps through the grid by first letter and follows your finger as you drag along it.
- The app has its own ID, so it installs next to official Dolphin with separate settings and saves.

Frontends that launch Dolphin, such as Cocoon, can launch this app the same way.

## Releases

Releases follow Dolphin's. When Dolphin publishes a stable release, it's merged into this fork and a matching Android build goes up on the [Releases page](https://github.com/ThePrismSystem/dolphin-romm/releases).

## Setting up RomM

1. Open the app, open the ⋮ menu and choose RomM.
2. Enter the server address, username and password, then tap Sign in. If the server only answers plain HTTP, the app asks you to allow it. If the server uses a certificate from your own CA, install that CA in Android's settings first.
3. The first time, the app downloads the library list and reads each game's details, adding games to the grid as it goes. On an AYN Thor, 1,800 games took about 8 minutes. After that the list is cached and restarts are instant. The library list refreshes in the background once a day, or right away with Refresh library.

If a VPN app runs on the device, exclude Dolphin RomM from it, or the app may not reach a server on your local network.

Only ISO, GCM, RVZ, WIA, WBFS, CISO, GCZ, TGC and WAD files from RomM's GameCube and Wii platforms are listed. NFS, DOL and ELF files aren't streamed.

### Known limits

- GameCube saves are synced per game, so they don't appear in RomM's shared memory card for in-browser play.
- Saves aren't synced if you set a custom Wii NAND folder or a custom GCI folder for Slot A.
- RomM games stay listed while RomM is unreachable, but they can't start.
- The Android TV interface has no search or letter bar.

## Building

Build the RomM-On-Demand library first, then build Dolphin for Android as usual (see [Dolphin's readme](https://github.com/dolphin-emu/dolphin#building) and [AndroidSetup.md](AndroidSetup.md)):

```sh
git submodule update --init --recursive
Externals/RomM-On-Demand/android/build-libromm.sh arm64-v8a Source/Android/romm/sdk
```

The script needs git, CMake, Ninja, Perl, make and an Android NDK. It puts `libromm.so` where Gradle picks it up.

Edits to Dolphin's own files are kept small and marked with `RomM` or `fork` comments, so Dolphin's releases merge in with few conflicts. Most of the fork's code is in new files under `org.dolphinemu.dolphinemu.romm` and `Source/Android/romm`.

## License

Like Dolphin, Dolphin RomM is licensed under the GNU GPL version 2 or any later version. See [COPYING](COPYING). RomM-On-Demand is under the MIT license.

## Official Dolphin

For official Dolphin on every platform, see [dolphin-emu.org](https://dolphin-emu.org/) or [dolphin-emu/dolphin](https://github.com/dolphin-emu/dolphin).
