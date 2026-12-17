// Copyright 2026 Dolphin Emulator Project
// SPDX-License-Identifier: GPL-2.0-or-later

#include <gtest/gtest.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <memory>
#include <mutex>
#include <numeric>
#include <optional>
#include <string>
#include <vector>

#include "Common/CommonTypes.h"
#include "Common/DirectIOFile.h"
#include "Common/FileUtil.h"
#include "Common/VirtualFile.h"
#include "UICommon/GameFileCache.h"

namespace
{
constexpr u64 SOURCE_SIZE = 4096;

class MemoryFile final : public File::VirtualFile
{
public:
  explicit MemoryFile(std::vector<u8> data, std::atomic<int>* live_count)
      : m_data(std::move(data)), m_live_count(live_count)
  {
    ++*m_live_count;
  }
  ~MemoryFile() override { --*m_live_count; }

  bool ReadAt(u64 offset, u8* out_ptr, u64 size) override
  {
    if (offset > m_data.size() || size > m_data.size() - offset)
      return false;
    std::copy_n(m_data.begin() + offset, size, out_ptr);
    return true;
  }

  u64 GetSize() const override { return m_data.size(); }

private:
  std::vector<u8> m_data;
  std::atomic<int>* m_live_count;
};

class VirtualFileTest : public testing::Test
{
protected:
  static constexpr const char* PREFIX = "vfstest://";
  static constexpr const char* KNOWN_PATH = "vfstest://1/game.iso";
  static constexpr const char* UNKNOWN_PATH = "vfstest://2/missing.iso";

  void SetUp() override
  {
    std::vector<u8> data(SOURCE_SIZE);
    std::iota(data.begin(), data.end(), u8(0));
    m_data = data;

    File::RegisterVirtualFileScheme(
        PREFIX, {.open =
                     [this](const std::string& path) -> std::shared_ptr<File::VirtualFile> {
                       if (path != KNOWN_PATH)
                         return nullptr;
                       return std::make_shared<MemoryFile>(m_data, &m_live_count);
                     },
                 .stat = [](const std::string& path) -> std::optional<u64> {
                   if (path != KNOWN_PATH)
                     return std::nullopt;
                   return SOURCE_SIZE;
                 }});
  }

  void TearDown() override { File::UnregisterVirtualFileScheme(PREFIX); }

  std::vector<u8> m_data;
  std::atomic<int> m_live_count = 0;
};
}  // namespace

TEST_F(VirtualFileTest, RecognizesOnlyRegisteredPrefixes)
{
  EXPECT_TRUE(File::IsVirtualPath(KNOWN_PATH));
  EXPECT_TRUE(File::IsVirtualPath(UNKNOWN_PATH));
  EXPECT_FALSE(File::IsVirtualPath("/sdcard/game.iso"));
  EXPECT_FALSE(File::IsVirtualPath("other://1/game.iso"));

  File::UnregisterVirtualFileScheme(PREFIX);
  EXPECT_FALSE(File::IsVirtualPath(KNOWN_PATH));
}

TEST_F(VirtualFileTest, DirectIOFileReadsThroughTheScheme)
{
  File::DirectIOFile file(KNOWN_PATH, File::AccessMode::Read);
  ASSERT_TRUE(file.IsOpen());
  EXPECT_EQ(file.GetSize(), SOURCE_SIZE);

  std::array<u8, 16> buffer{};
  ASSERT_TRUE(file.OffsetRead(300, buffer));
  for (size_t i = 0; i < buffer.size(); ++i)
    EXPECT_EQ(buffer[i], m_data[300 + i]);

  ASSERT_TRUE(file.Read(buffer));
  EXPECT_EQ(file.Tell(), buffer.size());
  EXPECT_EQ(buffer[0], m_data[0]);

  ASSERT_TRUE(file.Seek(-4, File::SeekOrigin::End));
  EXPECT_EQ(file.Tell(), SOURCE_SIZE - 4);
  EXPECT_FALSE(file.Read(buffer)) << "reading past the end must fail";
}

TEST_F(VirtualFileTest, DirectIOFileRefusesWritesAndUnknownPaths)
{
  File::DirectIOFile writable(KNOWN_PATH, File::AccessMode::ReadAndWrite);
  EXPECT_FALSE(writable.IsOpen());

  File::DirectIOFile missing(UNKNOWN_PATH, File::AccessMode::Read);
  EXPECT_FALSE(missing.IsOpen());

  File::DirectIOFile file(KNOWN_PATH, File::AccessMode::Read);
  ASSERT_TRUE(file.IsOpen());
  const std::array<u8, 4> data{1, 2, 3, 4};
  EXPECT_FALSE(file.OffsetWrite(0, data));
}

TEST_F(VirtualFileTest, CopiesShareTheSourceButKeepTheirOwnPosition)
{
  File::DirectIOFile file(KNOWN_PATH, File::AccessMode::Read);
  ASSERT_TRUE(file.Seek(100, File::SeekOrigin::Begin));

  File::DirectIOFile copy = file;
  ASSERT_TRUE(copy.IsOpen());
  EXPECT_EQ(copy.Tell(), 100u);
  EXPECT_EQ(m_live_count, 1) << "a copy reuses the open source";

  std::array<u8, 1> byte{};
  ASSERT_TRUE(copy.Read(byte));
  EXPECT_EQ(byte[0], m_data[100]);
  EXPECT_EQ(file.Tell(), 100u);

  EXPECT_TRUE(file.Close());
  EXPECT_FALSE(file.IsOpen());
  EXPECT_TRUE(copy.IsOpen());
  EXPECT_EQ(m_live_count, 1);

  EXPECT_TRUE(copy.Close());
  EXPECT_EQ(m_live_count, 0) << "the source is released with its last user";
}

TEST_F(VirtualFileTest, MovedFileKeepsTheSource)
{
  File::DirectIOFile file(KNOWN_PATH, File::AccessMode::Read);
  File::DirectIOFile moved = std::move(file);
  EXPECT_TRUE(moved.IsOpen());
  EXPECT_EQ(moved.GetSize(), SOURCE_SIZE);
}

TEST_F(VirtualFileTest, FileInfoAnswersFromTheStatFunction)
{
  EXPECT_TRUE(File::Exists(KNOWN_PATH));
  EXPECT_TRUE(File::IsFile(KNOWN_PATH));
  EXPECT_FALSE(File::IsDirectory(KNOWN_PATH));
  EXPECT_EQ(File::GetSize(KNOWN_PATH), SOURCE_SIZE);
  EXPECT_EQ(m_live_count, 0) << "stat must not open the source";

  EXPECT_FALSE(File::Exists(UNKNOWN_PATH));
  EXPECT_FALSE(File::IsFile(UNKNOWN_PATH));
  EXPECT_EQ(File::GetSize(UNKNOWN_PATH), 0u);
}

// Games on a virtual file system are read over the network, so the game list reads them in
// parallel: each open here waits until two have overlapped, or gives up after 2 s.
TEST(VirtualGameScanTest, GameListReadsVirtualGamesAtTheSameTime)
{
  std::mutex mutex;
  std::condition_variable changed;
  int in_flight = 0;
  int most_in_flight = 0;
  File::RegisterVirtualFileScheme(
      "vfsscan://",
      {[&](const std::string&) -> std::shared_ptr<File::VirtualFile> {
         std::unique_lock lock(mutex);
         most_in_flight = std::max(most_in_flight, ++in_flight);
         changed.notify_all();
         changed.wait_for(lock, std::chrono::seconds(2), [&] { return most_in_flight >= 2; });
         --in_flight;
         return nullptr;
       },
       [](const std::string&) -> std::optional<u64> { return SOURCE_SIZE; }});

  const std::vector<std::string> paths{"vfsscan://1/a.iso", "vfsscan://2/b.iso",
                                       "vfsscan://3/c.iso"};
  UICommon::GameFileCache cache;
  cache.Update(paths);
  File::UnregisterVirtualFileScheme("vfsscan://");

  EXPECT_GE(most_in_flight, 2);
}
