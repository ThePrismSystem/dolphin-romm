// Copyright 2026 Dolphin Emulator Project
// SPDX-License-Identifier: GPL-2.0-or-later

#include "jni/RomM/RomMStreamStats.h"

#include <algorithm>
#include <string>

#include <fmt/format.h>
#include <picojson.h>

namespace RomM
{
namespace
{
constexpr double MIB = 1024.0 * 1024.0;
constexpr double GIB = 1024.0 * MIB;

long long Milliseconds(StreamStats::Clock::duration duration)
{
  return std::chrono::duration_cast<std::chrono::milliseconds>(duration).count();
}

double Seconds(StreamStats::Clock::duration duration)
{
  return std::chrono::duration<double>(duration).count();
}
}  // namespace

std::optional<FileSample> ParseFileSample(std::string_view json, u64 file_size)
{
  picojson::value root;
  const char* position = json.data();
  const std::string error = picojson::parse(root, position, json.data() + json.size());
  if (!error.empty() || !root.is<picojson::object>())
    return std::nullopt;
  const picojson::object& stats = root.get<picojson::object>();

  const auto number = [&stats](const char* key) -> u64 {
    const auto it = stats.find(key);
    return it != stats.end() && it->second.is<double>() ?
               static_cast<u64>(it->second.get<double>()) :
               0;
  };
  const auto downloading = stats.find("downloading");

  FileSample sample;
  sample.file_size = file_size;
  sample.cached_bytes = number("cached_bytes");
  sample.downloading = downloading != stats.end() && downloading->second.is<bool>() &&
                       downloading->second.get<bool>();
  sample.http_requests = number("http_requests");
  sample.http_time_ms = number("http_time_ms");
  sample.http_errors = number("http_errors");
  sample.total_cached_bytes = number("total_cached_bytes");
  sample.max_cached_bytes = number("max_cached_bytes");
  sample.total_downloaded_bytes = number("total_downloaded_bytes");
  return sample;
}

void StreamStats::Reset()
{
  m_read_started.store(0);
  std::lock_guard lock(m_mutex);
  m_sample.reset();
  m_sampled_at = {};
  m_bytes_per_second = 0;
  m_waits = 0;
  m_longest_wait = {};
  m_total_wait = {};
  m_last_wait = {};
  m_last_wait_at = {};
}

void StreamStats::ReadStarted(Clock::time_point at)
{
  m_read_started.store(at.time_since_epoch().count());
}

void StreamStats::ReadFinished(Clock::time_point started, Clock::time_point finished)
{
  Clock::rep expected = started.time_since_epoch().count();
  m_read_started.compare_exchange_strong(expected, 0);

  const Clock::duration took = finished - started;
  if (took < WAIT_THRESHOLD)
    return;
  std::lock_guard lock(m_mutex);
  ++m_waits;
  m_total_wait += took;
  m_longest_wait = std::max(m_longest_wait, took);
  m_last_wait = took;
  m_last_wait_at = finished;
}

void StreamStats::Sampled(const FileSample& sample, Clock::time_point at)
{
  std::lock_guard lock(m_mutex);
  if (m_sample && at > m_sampled_at &&
      sample.total_downloaded_bytes >= m_sample->total_downloaded_bytes)
  {
    m_bytes_per_second = (sample.total_downloaded_bytes - m_sample->total_downloaded_bytes) /
                         Seconds(at - m_sampled_at);
  }
  m_sample = sample;
  m_sampled_at = at;
}

std::vector<StreamingStats::Line> StreamStats::Lines(Clock::time_point now) const
{
  std::lock_guard lock(m_mutex);
  if (!m_sample)
    return {};
  const FileSample& sample = *m_sample;
  std::vector<StreamingStats::Line> lines;

  const u64 percent = sample.file_size ? sample.cached_bytes * 100 / sample.file_size : 0;
  lines.push_back({fmt::format("Game in memory: {} / {} MB ({}%)",
                               sample.cached_bytes / static_cast<u64>(MIB),
                               sample.file_size / static_cast<u64>(MIB), percent)});

  const char* const download = sample.downloading                   ? "full download running" :
                               sample.cached_bytes >= sample.file_size ? "game fully in memory" :
                                                                         "full download off";
  lines.push_back({fmt::format("Download: {:.1f} MB/s ({})", m_bytes_per_second / MIB, download)});

  const Clock::rep started = m_read_started.load();
  const Clock::duration waiting =
      started ? now - Clock::time_point(Clock::duration(started)) : Clock::duration{};
  if (started && waiting >= WAIT_THRESHOLD)
    lines.push_back({fmt::format("Network: waiting {} ms", Milliseconds(waiting)), true});
  else
    lines.push_back({"Network: not waiting"});

  if (m_waits == 0)
  {
    lines.push_back({fmt::format("Waits over {} ms: none", WAIT_THRESHOLD.count())});
  }
  else
  {
    lines.push_back({fmt::format("Waits over {} ms: {}, longest {} ms, total {:.1f} s",
                                 WAIT_THRESHOLD.count(), m_waits, Milliseconds(m_longest_wait),
                                 Seconds(m_total_wait))});
    lines.push_back({fmt::format(
        "Last wait: {} ms, {} s ago", Milliseconds(m_last_wait),
        std::chrono::duration_cast<std::chrono::seconds>(now - m_last_wait_at).count())});
  }

  const u64 average = sample.http_requests ? sample.http_time_ms / sample.http_requests : 0;
  lines.push_back({fmt::format("Requests: {}, avg {} ms, errors {}", sample.http_requests, average,
                               sample.http_errors),
                   sample.http_errors > 0});
  lines.push_back({fmt::format("Cache: {:.1f} / {:.1f} GB", sample.total_cached_bytes / GIB,
                               sample.max_cached_bytes / GIB)});
  return lines;
}
}  // namespace RomM
