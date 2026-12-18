// Copyright 2026 Dolphin Emulator Project
// SPDX-License-Identifier: GPL-2.0-or-later

// End-to-end check of RomM streaming on a desktop build: a live RomM server, RomM-On-Demand and
// Dolphin's own disc and game list code reading a "romm://" path. Needs a server with a GameCube
// disc whose game ID is ROMM_TEST_GAME_ID, given by ROMM_TEST_URL / _USER / _PASSWORD.

#include <gtest/gtest.h>

#include <algorithm>
#include <array>
#include <cstdlib>
#include <filesystem>
#include <memory>
#include <optional>
#include <string>
#include <unordered_map>
#include <vector>

#include <picojson.h>
#include <romm/romm.h>

#include "Common/Config/Config.h"
#include "Common/DirectIOFile.h"
#include "Common/FileUtil.h"
#include "Common/ScopeGuard.h"
#include "Core/Config/UISettings.h"
#include "Core/ConfigManager.h"
#include "DiscIO/Volume.h"
#include "UICommon/GameFile.h"
#include "UICommon/GameFileCache.h"
#include "UICommon/UICommon.h"
#include "RomMEngine.h"
#include "jni/RomM/RomMDolphin.h"

namespace
{
std::optional<std::string> Env(const char* name)
{
  const char* value = std::getenv(name);
  return value && *value ? std::optional<std::string>(value) : std::nullopt;
}

struct CatalogFile
{
  u64 id;
  u64 size;
  std::string name;
};

std::string PathOf(const CatalogFile& file)
{
  return "romm://" + std::to_string(file.id) + "/" + file.name;
}

std::vector<CatalogFile> ListFiles(romm_engine_t* engine)
{
  size_t required = 0;
  EXPECT_EQ(romm_engine_list_files(engine, nullptr, 0, &required), ROMM_ERROR_BUFFER_TOO_SMALL);
  std::string buffer(required, '\0');
  EXPECT_EQ(romm_engine_list_files(engine, buffer.data(), buffer.size(), &required), ROMM_OK);
  buffer.resize(required - 1);

  picojson::value root;
  EXPECT_TRUE(picojson::parse(root, buffer).empty());
  std::vector<CatalogFile> files;
  for (const picojson::value& entry : root.get<picojson::array>())
  {
    files.push_back({u64(entry.get("file_id").get<double>()),
                     u64(entry.get("size_bytes").get<double>()),
                     entry.get("filename").get<std::string>()});
  }
  return files;
}
}  // namespace

// Connects an engine to the test server and installs it, so romm:// paths stream from it.
class RomMStreamTest : public testing::Test
{
protected:
  void SetUp() override
  {
    const auto url = Env("ROMM_TEST_URL");
    const auto user = Env("ROMM_TEST_USER");
    const auto password = Env("ROMM_TEST_PASSWORD");
    if (!url || !user || !password)
      GTEST_SKIP() << "ROMM_TEST_URL, ROMM_TEST_USER and ROMM_TEST_PASSWORD are not set";

    m_dir = std::filesystem::temp_directory_path() / "dolphin-romm-stream-test";
    std::filesystem::remove_all(m_dir);
    std::filesystem::create_directories(m_dir / "engine");

    ASSERT_EQ(romm_engine_create((m_dir / "engine").c_str(), R"(["ngc","wii"])", &m_engine),
              ROMM_OK);
    ASSERT_EQ(romm_engine_configure_session(m_engine, url->c_str(), user->c_str(),
                                            password->c_str(), 1),
              ROMM_OK);
    ASSERT_EQ(romm_engine_connect(m_engine, 1), ROMM_OK);

    m_files = ListFiles(m_engine);
    ASSERT_FALSE(m_files.empty());

    std::unordered_map<u64, RomM::KnownFile> known;
    for (const CatalogFile& file : m_files)
      known.emplace(file.id, RomM::KnownFile{PathOf(file), file.size});
    RomM::InstallEngine(m_engine);
    RomMDolphin::Install();
    RomM::SetKnownFiles(known);
    RomM::TakeOpenedFileIds();
  }

  void TearDown() override
  {
    if (m_engine)
      romm_engine_disconnect(m_engine);
  }

  std::filesystem::path m_dir;
  romm_engine_t* m_engine = nullptr;
  std::vector<CatalogFile> m_files;
};

TEST_F(RomMStreamTest, DolphinReadsAGameStreamedFromRomM)
{
  const std::string game_id = Env("ROMM_TEST_GAME_ID").value_or("GTSE01");
  const std::vector<CatalogFile>& files = m_files;

  // Looking a file up doesn't open it.
  ASSERT_TRUE(File::Exists(PathOf(files.front())));
  EXPECT_TRUE(RomM::TakeOpenedFileIds().empty());

  bool found = false;
  for (const CatalogFile& file : files)
  {
    const std::string path = PathOf(file);
    SCOPED_TRACE(path);
    ASSERT_TRUE(File::Exists(path));
    ASSERT_EQ(File::GetSize(path), file.size);

    // The last bytes of the file come over the stream too.
    File::DirectIOFile raw(path, File::AccessMode::Read);
    ASSERT_TRUE(raw.IsOpen());
    std::array<u8, 16> tail{};
    ASSERT_TRUE(raw.OffsetRead(file.size - tail.size(), tail));

    const std::unique_ptr<DiscIO::Volume> volume = DiscIO::CreateVolume(path);
    if (volume && volume->GetGameID() == game_id)
    {
      found = true;
      const UICommon::GameFile game(path);
      EXPECT_TRUE(game.IsValid());
      EXPECT_EQ(game.GetGameID(), game_id);
      EXPECT_EQ(game.GetFileSize(), file.size);
    }
  }
  EXPECT_TRUE(found) << "no streamed disc reported game ID " << game_id;

  // Every file read above is reported once, then the list starts over.
  std::vector<u64> opened = RomM::TakeOpenedFileIds();
  std::sort(opened.begin(), opened.end());
  std::vector<u64> expected;
  for (const CatalogFile& file : files)
    expected.push_back(file.id);
  std::sort(expected.begin(), expected.end());
  EXPECT_EQ(opened, expected);
  EXPECT_TRUE(RomM::TakeOpenedFileIds().empty());

  EXPECT_FALSE(File::Exists("romm://999999999/missing.iso"));
  // A known id with another file name (e.g. a derived cover path) is not that file.
  EXPECT_FALSE(File::Exists("romm://" + std::to_string(files.front().id) + "/game.cover.png"));
  EXPECT_EQ(DiscIO::CreateVolume("romm://999999999/missing.iso"), nullptr);
}

// Dolphin's game list keeps what it read about each game in a cache file, so that a restart
// doesn't read every game again; for streamed games that would mean the whole library.
TEST_F(RomMStreamTest, GameListCacheKeepsStreamedGamesAcrossRestarts)
{
  UICommon::SetUserDirectory((m_dir / "user").string());
  UICommon::CreateDirectories();
  Config::Init();
  SConfig::Init();
  Common::ScopeGuard config_guard([] {
    SConfig::Shutdown();
    Config::Shutdown();
  });
  // As on Android, where the app fetches covers itself.
  Config::SetCurrent(Config::MAIN_USE_GAME_COVERS, false);

  std::vector<std::string> paths;
  for (const CatalogFile& file : m_files)
    paths.push_back(PathOf(file));

  UICommon::GameFileCache cache;
  ASSERT_TRUE(cache.Update(paths));
  cache.UpdateAdditionalMetadata();
  ASSERT_TRUE(cache.Save());
  const size_t game_count = cache.GetSize();
  ASSERT_GT(game_count, 0u);
  RomM::TakeOpenedFileIds();

  UICommon::GameFileCache restarted;
  ASSERT_TRUE(restarted.Load());
  EXPECT_EQ(restarted.GetSize(), game_count);
  EXPECT_FALSE(restarted.Update(paths));
  EXPECT_FALSE(restarted.UpdateAdditionalMetadata());
  EXPECT_TRUE(RomM::TakeOpenedFileIds().empty()) << "a restart read streamed games again";
}
