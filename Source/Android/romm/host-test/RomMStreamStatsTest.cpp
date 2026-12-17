// Copyright 2026 Dolphin Emulator Project
// SPDX-License-Identifier: GPL-2.0-or-later

#include <gtest/gtest.h>

#include <chrono>
#include <string>
#include <vector>

#include "jni/RomM/RomMStreamStats.h"

namespace
{
using namespace std::chrono_literals;
using Clock = RomM::StreamStats::Clock;
using Lines = std::vector<StreamingStats::Line>;

constexpr u64 MIB = 1024 * 1024;
constexpr u64 GIB = 1024 * MIB;
const Clock::time_point T0 = Clock::time_point{} + 1h;

RomM::FileSample Sample(u64 cached = 700 * MIB, u64 downloaded = 100 * MIB)
{
  RomM::FileSample sample;
  sample.file_size = 1400 * MIB;
  sample.cached_bytes = cached;
  sample.downloading = true;
  sample.http_requests = 100;
  sample.http_time_ms = 4500;
  sample.total_cached_bytes = GIB + GIB / 2;
  sample.max_cached_bytes = 2 * GIB;
  sample.total_downloaded_bytes = downloaded;
  return sample;
}

// The line starting with `start`, or an empty line when there is none.
StreamingStats::Line Find(const Lines& lines, const std::string& start)
{
  for (const StreamingStats::Line& line : lines)
  {
    if (line.text.starts_with(start))
      return line;
  }
  return {};
}
}  // namespace

TEST(RomMStreamStats, ShowsNothingBeforeTheFirstSample)
{
  RomM::StreamStats stats;
  EXPECT_TRUE(stats.Lines(T0).empty());
}

TEST(RomMStreamStats, ShowsHowMuchOfTheGameIsInMemory)
{
  RomM::StreamStats stats;
  stats.Sampled(Sample(), T0);
  EXPECT_EQ(Find(stats.Lines(T0), "Game in memory").text, "Game in memory: 700 / 1400 MB (50%)");
}

TEST(RomMStreamStats, RoundsTheShareInMemoryDown)
{
  RomM::StreamStats stats;
  stats.Sampled(Sample(1399 * MIB), T0);
  EXPECT_EQ(Find(stats.Lines(T0), "Game in memory").text, "Game in memory: 1399 / 1400 MB (99%)");
}

TEST(RomMStreamStats, DownloadSpeedComesFromTheLastTwoSamples)
{
  RomM::StreamStats stats;
  stats.Sampled(Sample(700 * MIB, 100 * MIB), T0);
  EXPECT_EQ(Find(stats.Lines(T0), "Download").text, "Download: 0.0 MB/s (full download running)");
  stats.Sampled(Sample(710 * MIB, 110 * MIB), T0 + 500ms);
  EXPECT_EQ(Find(stats.Lines(T0 + 500ms), "Download").text,
            "Download: 20.0 MB/s (full download running)");
}

TEST(RomMStreamStats, SaysWhenTheWholeGameIsInMemory)
{
  RomM::StreamStats stats;
  RomM::FileSample sample = Sample(1400 * MIB);
  sample.downloading = false;
  stats.Sampled(sample, T0);
  EXPECT_EQ(Find(stats.Lines(T0), "Download").text, "Download: 0.0 MB/s (game fully in memory)");
}

TEST(RomMStreamStats, SaysWhenTheFullDownloadIsOff)
{
  RomM::StreamStats stats;
  RomM::FileSample sample = Sample();
  sample.downloading = false;
  stats.Sampled(sample, T0);
  EXPECT_EQ(Find(stats.Lines(T0), "Download").text, "Download: 0.0 MB/s (full download off)");
}

TEST(RomMStreamStats, FastReadsAreNotWaits)
{
  RomM::StreamStats stats;
  stats.Sampled(Sample(), T0);
  stats.ReadStarted(T0);
  stats.ReadFinished(T0, T0 + 5ms);
  const Lines lines = stats.Lines(T0 + 1s);
  EXPECT_EQ(Find(lines, "Network").text, "Network: not waiting");
  EXPECT_FALSE(Find(lines, "Network").warning);
  EXPECT_EQ(Find(lines, "Waits").text, "Waits over 20 ms: none");
  EXPECT_EQ(Find(lines, "Last wait").text, "");
}

TEST(RomMStreamStats, ShowsAReadWaitingOnTheNetwork)
{
  RomM::StreamStats stats;
  stats.Sampled(Sample(), T0);
  stats.ReadStarted(T0);
  EXPECT_EQ(Find(stats.Lines(T0 + 10ms), "Network").text, "Network: not waiting");
  const StreamingStats::Line waiting = Find(stats.Lines(T0 + 340ms), "Network");
  EXPECT_EQ(waiting.text, "Network: waiting 340 ms");
  EXPECT_TRUE(waiting.warning);
}

TEST(RomMStreamStats, CountsSlowReads)
{
  RomM::StreamStats stats;
  stats.Sampled(Sample(), T0);
  stats.ReadStarted(T0);
  stats.ReadFinished(T0, T0 + 100ms);
  stats.ReadStarted(T0 + 1s);
  stats.ReadFinished(T0 + 1s, T0 + 1s + 420ms);
  const Lines lines = stats.Lines(T0 + 4500ms);
  EXPECT_EQ(Find(lines, "Network").text, "Network: not waiting");
  EXPECT_EQ(Find(lines, "Waits").text, "Waits over 20 ms: 2, longest 420 ms, total 0.5 s");
  EXPECT_EQ(Find(lines, "Last wait").text, "Last wait: 420 ms, 3 s ago");
}

TEST(RomMStreamStats, ShowsRequestsAndCache)
{
  RomM::StreamStats stats;
  stats.Sampled(Sample(), T0);
  const Lines lines = stats.Lines(T0);
  EXPECT_EQ(Find(lines, "Requests").text, "Requests: 100, avg 45 ms, errors 0");
  EXPECT_FALSE(Find(lines, "Requests").warning);
  EXPECT_EQ(Find(lines, "Cache").text, "Cache: 1.5 / 2.0 GB");
}

TEST(RomMStreamStats, WarnsAboutRequestErrors)
{
  RomM::StreamStats stats;
  RomM::FileSample sample = Sample();
  sample.http_errors = 2;
  stats.Sampled(sample, T0);
  EXPECT_TRUE(Find(stats.Lines(T0), "Requests").warning);
}

TEST(RomMStreamStats, ResetForgetsTheLastGame)
{
  RomM::StreamStats stats;
  stats.Sampled(Sample(), T0);
  stats.ReadStarted(T0);
  stats.ReadFinished(T0, T0 + 100ms);
  stats.ReadStarted(T0 + 1s);
  stats.Reset();
  EXPECT_TRUE(stats.Lines(T0 + 2s).empty());
  stats.Sampled(Sample(), T0 + 2s);
  const Lines lines = stats.Lines(T0 + 3s);
  EXPECT_EQ(Find(lines, "Network").text, "Network: not waiting");
  EXPECT_EQ(Find(lines, "Waits").text, "Waits over 20 ms: none");
  EXPECT_EQ(Find(lines, "Download").text, "Download: 0.0 MB/s (full download running)");
}

TEST(RomMStreamStats, ParsesTheEngineFileStats)
{
  const std::optional<RomM::FileSample> sample = RomM::ParseFileSample(
      R"({"cached_bytes":4,"downloaded_bytes":6,"http_requests":2,"http_time_ms":30,)"
      R"("http_errors":1,"cache_hits":0,"cache_misses":2,"total_cached_bytes":8,)"
      R"("max_cached_bytes":16,"total_downloaded_bytes":12,"downloading":true})",
      100);
  ASSERT_TRUE(sample);
  EXPECT_EQ(sample->file_size, 100u);
  EXPECT_EQ(sample->cached_bytes, 4u);
  EXPECT_TRUE(sample->downloading);
  EXPECT_EQ(sample->http_requests, 2u);
  EXPECT_EQ(sample->http_time_ms, 30u);
  EXPECT_EQ(sample->http_errors, 1u);
  EXPECT_EQ(sample->total_cached_bytes, 8u);
  EXPECT_EQ(sample->max_cached_bytes, 16u);
  EXPECT_EQ(sample->total_downloaded_bytes, 12u);
}

TEST(RomMStreamStats, RejectsStatsThatArentAnObject)
{
  EXPECT_FALSE(RomM::ParseFileSample("not json", 100));
  EXPECT_FALSE(RomM::ParseFileSample("[1, 2]", 100));
}
