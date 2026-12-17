// Copyright 2026 Dolphin Emulator Project
// SPDX-License-Identifier: GPL-2.0-or-later

#include "jni/RomM/RomMStream.h"

#include <array>
#include <atomic>
#include <charconv>
#include <chrono>
#include <memory>
#include <mutex>
#include <shared_mutex>
#include <string>
#include <unordered_set>
#include <utility>
#include <vector>

#include "Common/Logging/Log.h"
#include "Common/ScopeGuard.h"
#include "Common/VirtualFile.h"
#include "VideoCommon/StreamingStats.h"
#include "jni/RomM/RomMStreamStats.h"

namespace RomM
{
namespace
{
constexpr std::string_view PATH_PREFIX = "romm://";

std::atomic<romm_engine_t*> s_engine = nullptr;

std::shared_mutex s_files_mutex;
std::unordered_map<u64, KnownFile> s_files;

std::mutex s_opened_mutex;
std::unordered_set<u64> s_opened;

// The game being played, for the streaming stats panel; 0 before any RomM game boots.
std::atomic<u64> s_played_file = 0;
StreamStats s_stats;
constexpr std::chrono::milliseconds STATS_POLL_INTERVAL{500};

// The size of the file at exactly this path, if it is one of the known catalog files.
std::optional<u64> KnownSize(std::string_view path)
{
  const std::optional<u64> file_id = ParseFileId(path);
  if (!file_id)
    return std::nullopt;
  std::shared_lock lock(s_files_mutex);
  const auto it = s_files.find(*file_id);
  if (it == s_files.end() || it->second.path != path)
    return std::nullopt;
  return it->second.size;
}

class RomMFile final : public File::VirtualFile
{
public:
  RomMFile(romm_engine_t* engine, romm_handle_t handle, u64 file_id, u64 size)
      : m_engine(engine), m_handle(handle), m_file_id(file_id), m_size(size)
  {
  }

  ~RomMFile() override { romm_engine_close_file(m_engine, m_handle); }

  RomMFile(const RomMFile&) = delete;
  RomMFile& operator=(const RomMFile&) = delete;

  bool ReadAt(u64 offset, u8* out_ptr, u64 size) override
  {
    if (offset > m_size || size > m_size - offset)
      return false;

    const bool timed = m_file_id == s_played_file.load(std::memory_order_relaxed);
    const StreamStats::Clock::time_point started = StreamStats::Clock::now();
    if (timed)
      s_stats.ReadStarted(started);
    Common::ScopeGuard finished([&] {
      if (timed)
        s_stats.ReadFinished(started, StreamStats::Clock::now());
    });

    // The engine may return fewer bytes than requested; keep asking until the request is filled.
    while (size != 0)
    {
      size_t count = 0;
      const romm_result_t result =
          romm_engine_read_at(m_engine, m_handle, offset, out_ptr, size, &count);
      if (result != ROMM_OK || count == 0)
      {
        ERROR_LOG_FMT(COMMON, "RomM: read of {} bytes at {} failed: {}", size, offset,
                      romm_result_string(result));
        return false;
      }
      offset += count;
      out_ptr += count;
      size -= count;
    }
    return true;
  }

  u64 GetSize() const override { return m_size; }

private:
  romm_engine_t* const m_engine;
  const romm_handle_t m_handle;
  const u64 m_file_id;
  const u64 m_size;
};

std::shared_ptr<File::VirtualFile> OpenPath(const std::string& path)
{
  romm_engine_t* const engine = s_engine.load();
  const std::optional<u64> file_id = ParseFileId(path);
  if (!engine || !file_id)
    return nullptr;

  const std::optional<u64> size = KnownSize(path);
  if (!size)
    return nullptr;

  romm_handle_t handle = 0;
  const romm_result_t result = romm_engine_open_file(engine, *file_id, &handle);
  if (result != ROMM_OK)
  {
    ERROR_LOG_FMT(COMMON, "RomM: opening {} failed: {}", path, romm_result_string(result));
    return nullptr;
  }
  {
    std::lock_guard lock(s_opened_mutex);
    s_opened.insert(*file_id);
  }
  return std::make_shared<RomMFile>(engine, handle, *file_id, *size);
}

std::optional<u64> StatPath(const std::string& path)
{
  return KnownSize(path);
}

std::optional<FileSample> PollFile(romm_engine_t* engine, u64 file_id)
{
  std::optional<u64> size;
  {
    std::shared_lock lock(s_files_mutex);
    const auto it = s_files.find(file_id);
    if (it != s_files.end())
      size = it->second.size;
  }
  if (!size)
    return std::nullopt;

  std::array<char, 1024> buffer{};
  size_t required = 0;
  if (romm_engine_file_stats(engine, file_id, buffer.data(), buffer.size(), &required) != ROMM_OK ||
      required == 0)
  {
    return std::nullopt;
  }
  return ParseFileSample(std::string_view(buffer.data(), required - 1), *size);
}

// Runs on the video thread.
std::vector<StreamingStats::Line> PanelLines()
{
  romm_engine_t* const engine = s_engine.load();
  const u64 file_id = s_played_file.load();
  if (!engine || !file_id)
    return {};

  static StreamStats::Clock::time_point s_last_poll{};
  const StreamStats::Clock::time_point now = StreamStats::Clock::now();
  if (now - s_last_poll >= STATS_POLL_INTERVAL)
  {
    s_last_poll = now;
    if (const std::optional<FileSample> sample = PollFile(engine, file_id))
      s_stats.Sampled(*sample, now);
  }
  return s_stats.Lines(now);
}
}  // namespace

void InstallEngine(romm_engine_t* engine)
{
  s_engine.store(engine);
  File::RegisterVirtualFileScheme(std::string(PATH_PREFIX), {.open = OpenPath, .stat = StatPath});
  StreamingStats::SetProvider(PanelLines);
}

void SetPlayedFile(u64 file_id)
{
  s_played_file.store(file_id);
  s_stats.Reset();
}

romm_engine_t* GetEngine()
{
  return s_engine.load();
}

void SetKnownFiles(std::unordered_map<u64, KnownFile> files)
{
  std::unique_lock lock(s_files_mutex);
  s_files = std::move(files);
}

std::vector<u64> TakeOpenedFileIds()
{
  std::unordered_set<u64> opened;
  {
    std::lock_guard lock(s_opened_mutex);
    opened.swap(s_opened);
  }
  return {opened.begin(), opened.end()};
}

std::optional<u64> ParseFileId(std::string_view path)
{
  if (!path.starts_with(PATH_PREFIX))
    return std::nullopt;
  path.remove_prefix(PATH_PREFIX.size());
  const std::string_view digits = path.substr(0, path.find('/'));
  u64 id = 0;
  const auto [end, error] = std::from_chars(digits.data(), digits.data() + digits.size(), id);
  if (digits.empty() || error != std::errc{} || end != digits.data() + digits.size())
    return std::nullopt;
  return id;
}
}  // namespace RomM
