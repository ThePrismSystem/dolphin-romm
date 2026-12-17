// Copyright 2026 Dolphin Emulator Project
// SPDX-License-Identifier: GPL-2.0-or-later

// The lines of the RomM streaming stats panel for the game being played, worked out from polls
// of the engine and from timed disc reads. No JNI or engine calls, so it can be tested anywhere.

#pragma once

#include <atomic>
#include <chrono>
#include <mutex>
#include <optional>
#include <string_view>
#include <vector>

#include "Common/CommonTypes.h"
#include "VideoCommon/StreamingStats.h"

namespace RomM
{
// One poll of romm_engine_file_stats for the game being played.
struct FileSample
{
  u64 file_size = 0;
  u64 cached_bytes = 0;
  bool downloading = false;
  u64 http_requests = 0;
  u64 http_time_ms = 0;
  u64 http_errors = 0;
  u64 total_cached_bytes = 0;
  u64 max_cached_bytes = 0;
  u64 total_downloaded_bytes = 0;
};

std::optional<FileSample> ParseFileSample(std::string_view json, u64 file_size);

class StreamStats
{
public:
  using Clock = std::chrono::steady_clock;

  // A disc read slower than this kept the game waiting on the network long enough to risk a
  // dropped frame.
  static constexpr std::chrono::milliseconds WAIT_THRESHOLD{20};

  // Forgets everything: a game is booting.
  void Reset();

  // Disc reads may come from several threads; only the latest read is shown as in progress.
  void ReadStarted(Clock::time_point at);
  void ReadFinished(Clock::time_point started, Clock::time_point finished);

  void Sampled(const FileSample& sample, Clock::time_point at);

  std::vector<StreamingStats::Line> Lines(Clock::time_point now) const;

private:
  std::atomic<Clock::rep> m_read_started{0};

  mutable std::mutex m_mutex;
  std::optional<FileSample> m_sample;
  Clock::time_point m_sampled_at{};
  double m_bytes_per_second = 0;
  u64 m_waits = 0;
  Clock::duration m_longest_wait{};
  Clock::duration m_total_wait{};
  Clock::duration m_last_wait{};
  Clock::time_point m_last_wait_at{};
};
}  // namespace RomM
