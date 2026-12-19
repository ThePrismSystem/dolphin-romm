// Copyright 2026 Dolphin Emulator Project
// SPDX-License-Identifier: GPL-2.0-or-later

#include "jni/RomM/RomMDolphin.h"

#include <cstddef>
#include <memory>
#include <optional>
#include <string>
#include <utility>
#include <vector>

#include "Common/CommonTypes.h"
#include "Common/VirtualFile.h"
#include "Core/Core.h"
#include "Core/System.h"
#include "RomMEngine.h"
#include "VideoCommon/StreamingStats.h"
#include "VideoCommon/VideoEvents.h"

namespace RomMDolphin
{
namespace
{
class RomMFile final : public File::VirtualFile
{
public:
  explicit RomMFile(std::unique_ptr<RomM::OpenFile> file) : m_file(std::move(file)) {}

  bool ReadAt(u64 offset, u8* out_ptr, u64 size) override
  {
    if (offset > m_file->Size() || size > m_file->Size() - offset)
      return false;
    return m_file->Read(offset, out_ptr, static_cast<std::size_t>(size)) == size;
  }

  u64 GetSize() const override { return m_file->Size(); }

private:
  const std::unique_ptr<RomM::OpenFile> m_file;
};

std::shared_ptr<File::VirtualFile> OpenPath(const std::string& path)
{
  std::unique_ptr<RomM::OpenFile> file = RomM::OpenFile::Open(path);
  if (!file)
    return nullptr;
  return std::make_shared<RomMFile>(std::move(file));
}

std::optional<u64> StatPath(const std::string& path)
{
  return RomM::KnownSize(path);
}

// Runs on the video thread.
std::vector<StreamingStats::Line> PanelLines()
{
  std::vector<StreamingStats::Line> lines;
  for (const RomM::Line& line : RomM::PanelLines())
    lines.push_back({line.text, line.warning});
  return lines;
}
}  // namespace

void Install()
{
  File::RegisterVirtualFileScheme("romm://", {.open = OpenPath, .stat = StatPath});
  StreamingStats::SetProvider(PanelLines);
  // Frames repeated because the game has no new one don't count.
  static const Common::EventHook s_frame_hook =
      GetVideoEvents().after_present_event.Register([](const PresentInfo& info) {
        if (info.reason != PresentInfo::PresentReason::VideoInterfaceDuplicate)
          RomM::FrameShown();
      });
  // Comes before Core::Stop waits for the CPU thread, which may be waiting for a read.
  static const Common::EventHook s_state_hook =
      Core::AddOnStateChangedCallback([](Core::State state) {
        if (state == Core::State::Stopping)
          Quit();
      });
}

void Quit()
{
  RomM::QuitGame();
}

bool IsDialogStuck()
{
  return Core::IsCPUThread() &&
         Core::GetState(Core::System::GetInstance()) == Core::State::Stopping;
}
}  // namespace RomMDolphin
