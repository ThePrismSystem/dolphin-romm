// Copyright 2026 Dolphin Emulator Project
// SPDX-License-Identifier: GPL-2.0-or-later

// Read-only files that live somewhere other than the filesystem, addressed by a path with a
// registered prefix (for example "romm://"). DirectIOFile and FileInfo divert such paths here,
// so every disc format reader can use them without knowing where the bytes come from.

#pragma once

#include <functional>
#include <memory>
#include <optional>
#include <string>
#include <string_view>

#include "Common/CommonTypes.h"

namespace File
{
class VirtualFile
{
public:
  virtual ~VirtualFile();

  // Must be thread safe: copies of a DirectIOFile share one VirtualFile.
  // Returns true only if all `size` bytes were read.
  virtual bool ReadAt(u64 offset, u8* out_ptr, u64 size) = 0;
  virtual u64 GetSize() const = 0;
};

struct VirtualFileScheme
{
  // Returns nullptr if the path can't be opened.
  std::function<std::shared_ptr<VirtualFile>(const std::string& path)> open;
  // Returns the size of the file without opening it, or nullopt if it doesn't exist.
  std::function<std::optional<u64>(const std::string& path)> stat;
};

void RegisterVirtualFileScheme(std::string prefix, VirtualFileScheme scheme);
void UnregisterVirtualFileScheme(std::string_view prefix);

bool IsVirtualPath(std::string_view path);
std::shared_ptr<VirtualFile> OpenVirtualFile(const std::string& path);
std::optional<u64> StatVirtualFile(const std::string& path);
}  // namespace File
