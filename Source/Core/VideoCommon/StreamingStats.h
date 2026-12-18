// Copyright 2026 Dolphin Emulator Project
// SPDX-License-Identifier: GPL-2.0-or-later

// RomM: an on-screen panel of game-streaming stats. The streaming frontend supplies the lines;
// this draws them while the "Show RomM Streaming Stats" graphics setting is on.

#pragma once

#include <functional>
#include <string>
#include <vector>

#include "Common/Config/Config.h"

namespace StreamingStats
{
extern const Config::Info<bool> GFX_SHOW_ROMM_STREAMING_STATS;

struct Line
{
  std::string text;
  bool warning = false;
};

// Called on the video thread once a frame while the panel is on. The panel is
// hidden when there are no lines.
using Provider = std::function<std::vector<Line>()>;
void SetProvider(Provider provider);

void Draw(float backbuffer_scale);
}  // namespace StreamingStats
