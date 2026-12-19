// Copyright 2026 Dolphin Emulator Project
// SPDX-License-Identifier: GPL-2.0-or-later

// Quitting a game while one of its reads waits for a RomM server that can't be reached. The server
// is a made-up one on a loopback port.

#include <gtest/gtest.h>

#include <chrono>
#include <filesystem>
#include <future>
#include <memory>

#include <romm/romm.h>

#include "Common/CommonTypes.h"
#include "Core/Core.h"
#include "RomMEngine.h"
#include "fake_romm.hpp"
#include "jni/RomM/RomMDolphin.h"

TEST(RomMQuitTest, StoppingEmulationEndsAReadThatWaitsForTheServer)
{
  using namespace std::chrono_literals;
  constexpr u64 GAME = 101;
  const auto dir = std::filesystem::temp_directory_path() / "dolphin-romm-quit-test";
  std::filesystem::remove_all(dir);
  std::filesystem::create_directories(dir);

  FakeRomM server;
  romm_engine_t* engine = nullptr;
  ASSERT_EQ(romm_engine_create(dir.c_str(), nullptr, &engine), ROMM_OK);
  ASSERT_EQ(romm_engine_configure_session(engine, server.address().c_str(), "u", "p", 1), ROMM_OK);
  ASSERT_EQ(romm_engine_connect(engine, 1), ROMM_OK);
  RomM::InstallEngine(engine);
  RomMDolphin::Install();
  RomM::SetKnownFiles({{GAME, {"romm://101/Game1.iso", FakeRomM::file_size}}});
  std::unique_ptr<RomM::OpenFile> file = RomM::OpenFile::Open("romm://101/Game1.iso");
  ASSERT_TRUE(file);
  RomM::SetPlayedFile(GAME);

  server.away = true;
  std::future<size_t> read = std::async(std::launch::async, [&] {
    u8 byte = 0;
    return file->Read(FakeRomM::file_size - 1, &byte, 1);
  });
  EXPECT_EQ(read.wait_for(2s), std::future_status::timeout) << "the read didn't wait";

  Core::NotifyStateChanged(Core::State::Running);
  EXPECT_EQ(read.wait_for(1s), std::future_status::timeout) << "only stopping ends it";

  Core::NotifyStateChanged(Core::State::Stopping);
  EXPECT_EQ(read.wait_for(5s), std::future_status::ready) << "the read still waits";
  RomM::QuitGame();
  EXPECT_EQ(read.get(), 0u);

  file.reset();
  RomM::SetKnownFiles({});
  RomM::InstallEngine(nullptr);
  romm_engine_destroy(engine);
  std::filesystem::remove_all(dir);
}
