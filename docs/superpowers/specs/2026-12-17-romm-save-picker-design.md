# RomM save picker

## Intent

When RomM has a game's saves that the Thor doesn't, the player picks which in-game save and which save states to use, instead of the app silently taking the newest. The player moves between devices and wants to know, and choose, what ends up on the Thor, including going back to an older save.

## Goals

- Before a game boots, show a picker when either:
  - the Thor has no in-game save and no save states for the game, and RomM has some; or
  - RomM has an in-game save or a state that changed since the Thor last synced it (another device uploaded it), whether or not the Thor's copy changed too.
- The picker has two sections:
  - **In-game save:** RomM's versions, newest first, with date and size. Pick one, or keep what the Thor has ("Keep the Thor's save"), or "No save" when the Thor has none. The newest RomM version is preselected.
  - **Save states:** one row per slot where RomM has a state the Thor doesn't, with its date and a checkbox, all checked. A note says states made by another Dolphin version may not load.
  - Buttons: "Use selected" and "Start without".
- A "RomM saves" item in the game's long-press menu opens the same picker at any time, listing every RomM version even when nothing changed. It warns before replacing what's on the Thor.
- After the choice, syncing carries on as now: saves and states upload when the game exits.

## Non-goals

- Saves from other emulators or apps (RetroArch, other RomM clients).
- RomM 5.5's device and snapshot sync API; the "Older client" label stays.
- Deleting or renaming saves on RomM from the Thor.

## Anti-goals

- A picker on every boot. The Thor's own uploads never trigger it, and a version the player turned down doesn't bring it back.
- Losing a Thor save the player didn't choose to lose. Before a RomM version replaces a Thor save or state that RomM doesn't have, the Thor's copy is uploaded, so it stays in RomM's history.

## Constraints

- The Thor is driven by a controller: the picker works with the D-pad and A/B.
- Launches from Cocoon and other launchers go through the same boot path, so they get the picker too.
- Looking up RomM's lists keeps the 20-second limit. Offline or timed out, the game boots with the Thor's saves, as now. Time spent in the picker doesn't count against the limit.
- The existing "sync saves" and "sync states" switches still apply: a switched-off kind has no section.
- Changes to upstream Dolphin files stay to a marked line or two.

## Approaches

1. **Picker in the existing pre-boot step (chosen).** The app already pauses boot to download saves; the picker shows there, over the emulation screen. Every launch path passes through it.
2. Picker in the game list before launching. Simpler UI, but launches from Cocoon would skip it.
3. Keep downloading the newest automatically and offer the choice only from the long-press menu. Doesn't present the saves when they matter, before playing.

## Design

- **Plan logic, unit-tested:** from the Thor's save and states, RomM's lists and the last-synced hashes, decide whether a picker is needed and what it offers. A RomM version counts as new when its hash differs from both the last-synced hash and any version the player turned down.
- **Applying a choice:** download the chosen save and the checked states. Upload a Thor copy first when it would be replaced and RomM doesn't have it. "Keep the Thor's save" marks RomM's version as turned down, and the Thor's save uploads on exit as usual. Unchecked state slots are marked turned down the same way.
- **Boot flow:** the pre-boot step fetches the lists (time limited), builds the plan, shows the picker on the main thread when needed, waits for the answer, applies it, then lets boot continue. With no picker needed, it behaves as today.
- **Picker UI:** a fork-owned dialog, list-based so focus moves with the D-pad.
- **Menu item:** one marked addition to the long-press menu, shown for games linked to RomM while signed in.

## Left to the builder

- Layout and wording.
- List length: the 20 newest versions.
