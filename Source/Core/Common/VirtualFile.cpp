// Copyright 2026 Dolphin Emulator Project
// SPDX-License-Identifier: GPL-2.0-or-later

#include "Common/VirtualFile.h"

#include <algorithm>
#include <atomic>
#include <mutex>
#include <shared_mutex>
#include <utility>
#include <vector>

namespace File
{
namespace
{
struct Registration
{
  std::string prefix;
  VirtualFileScheme scheme;
};

std::shared_mutex s_mutex;
std::vector<Registration> s_schemes;
// Checked first so that ordinary paths never touch the lock.
std::atomic<size_t> s_scheme_count = 0;

std::optional<VirtualFileScheme> FindScheme(std::string_view path)
{
  if (s_scheme_count.load(std::memory_order_acquire) == 0)
    return std::nullopt;

  std::shared_lock lock(s_mutex);
  const auto it = std::ranges::find_if(
      s_schemes, [path](const Registration& r) { return path.starts_with(r.prefix); });
  if (it == s_schemes.end())
    return std::nullopt;
  return it->scheme;
}
}  // namespace

VirtualFile::~VirtualFile() = default;

void RegisterVirtualFileScheme(std::string prefix, VirtualFileScheme scheme)
{
  std::unique_lock lock(s_mutex);
  std::erase_if(s_schemes, [&prefix](const Registration& r) { return r.prefix == prefix; });
  s_schemes.push_back({std::move(prefix), std::move(scheme)});
  s_scheme_count.store(s_schemes.size(), std::memory_order_release);
}

void UnregisterVirtualFileScheme(std::string_view prefix)
{
  std::unique_lock lock(s_mutex);
  std::erase_if(s_schemes, [prefix](const Registration& r) { return r.prefix == prefix; });
  s_scheme_count.store(s_schemes.size(), std::memory_order_release);
}

bool IsVirtualPath(std::string_view path)
{
  return FindScheme(path).has_value();
}

std::shared_ptr<VirtualFile> OpenVirtualFile(const std::string& path)
{
  const auto scheme = FindScheme(path);
  if (!scheme || !scheme->open)
    return nullptr;
  return scheme->open(path);
}

std::optional<u64> StatVirtualFile(const std::string& path)
{
  const auto scheme = FindScheme(path);
  if (!scheme || !scheme->stat)
    return std::nullopt;
  return scheme->stat(path);
}
}  // namespace File
