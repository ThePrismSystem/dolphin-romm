// Copyright 2026 Dolphin Emulator Project
// SPDX-License-Identifier: GPL-2.0-or-later

#include "VideoCommon/StreamingStats.h"

#include <mutex>
#include <utility>

#include <imgui.h>

namespace StreamingStats
{
const Config::Info<bool> GFX_SHOW_ROMM_STREAMING_STATS{
    {Config::System::GFX, "Settings", "ShowRomMStreamingStats"}, false};

namespace
{
std::mutex s_provider_mutex;
Provider s_provider;
}  // namespace

void SetProvider(Provider provider)
{
  std::lock_guard lock(s_provider_mutex);
  s_provider = std::move(provider);
}

void Draw(float backbuffer_scale)
{
  if (!Config::Get(GFX_SHOW_ROMM_STREAMING_STATS))
    return;

  Provider provider;
  {
    std::lock_guard lock(s_provider_mutex);
    provider = s_provider;
  }
  if (!provider)
    return;
  const std::vector<Line> lines = provider();
  if (lines.empty())
    return;

  // Bottom-left corner, clear of the speed and FPS panels on the right.
  const float padding = 10.0f * backbuffer_scale;
  ImGui::SetNextWindowPos(ImVec2(padding, ImGui::GetIO().DisplaySize.y - padding),
                          ImGuiCond_Always, ImVec2(0.0f, 1.0f));
  ImGui::SetNextWindowBgAlpha(0.7f);
  const auto flags = ImGuiWindowFlags_NoTitleBar | ImGuiWindowFlags_NoSavedSettings |
                     ImGuiWindowFlags_NoScrollbar | ImGuiWindowFlags_NoNav |
                     ImGuiWindowFlags_NoMove | ImGuiWindowFlags_AlwaysAutoResize |
                     ImGuiWindowFlags_NoFocusOnAppearing | ImGuiWindowFlags_NoInputs;
  if (ImGui::Begin("RomMStreamingStats", nullptr, flags))
  {
    for (const Line& line : lines)
    {
      const ImVec4 color =
          line.warning ? ImVec4(1.0f, 0.45f, 0.2f, 1.0f) : ImVec4(0.0f, 1.0f, 1.0f, 1.0f);
      ImGui::TextColored(color, "%s", line.text.c_str());
    }
  }
  ImGui::End();
}
}  // namespace StreamingStats
