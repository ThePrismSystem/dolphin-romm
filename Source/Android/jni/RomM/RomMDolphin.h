// Copyright 2026 Dolphin Emulator Project
// SPDX-License-Identifier: GPL-2.0-or-later

// RomM: serves "romm://" game files to Dolphin's core through the RomM kit, and feeds the kit's
// streaming stats to the on-screen panel. No JNI here, so it can be tested on a desktop build.

#pragma once

namespace RomMDolphin
{
// Registers the "romm://" scheme and the stats panel provider. Call once, before the game list
// is read; files open once the kit's engine is installed.
void Install();
}  // namespace RomMDolphin
