// Copyright 2026 Dolphin Emulator Project
// SPDX-License-Identifier: GPL-2.0-or-later

// Serves "romm://<file id>/<file name>" paths to Dolphin's core through File::VirtualFile, reading
// them with a RomM-On-Demand engine. No JNI here, so it can be exercised on a desktop build.

#pragma once

#include <optional>
#include <string>
#include <string_view>
#include <unordered_map>
#include <vector>

#include <romm/romm.h>

#include "Common/CommonTypes.h"

namespace RomM
{
// Registers the "romm://" scheme backed by this engine. The engine must outlive every read,
// so it is kept for the rest of the process.
void InstallEngine(romm_engine_t* engine);
romm_engine_t* GetEngine();

struct KnownFile
{
  std::string path;  // exactly as the game list uses it: "romm://<file id>/<file name>"
  u64 size;
};

// The catalog files that may be opened, keyed by catalog file id. Any other "romm://" path
// doesn't exist as far as the core is concerned.
void SetKnownFiles(std::unordered_map<u64, KnownFile> files);

std::optional<u64> ParseFileId(std::string_view path);

// The catalog file of the game that is booting. The streaming stats panel shows this file, and
// starts afresh with each call.
void SetPlayedFile(u64 file_id);

// The ids of catalog files opened since the last call. Lets the app show how far a game-list scan
// has got reading RomM games.
std::vector<u64> TakeOpenedFileIds();
}  // namespace RomM
