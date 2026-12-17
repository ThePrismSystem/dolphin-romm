// Copyright 2026 Dolphin Emulator Project
// SPDX-License-Identifier: GPL-2.0-or-later

// Exposes the RomM-On-Demand engine (libromm.so) to Kotlin (RomMNative.kt). Streaming itself
// lives in RomMStream.

#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <optional>
#include <unordered_map>
#include <vector>

#include <jni.h>
#include <romm/romm.h>

#include "Common/CommonTypes.h"
#include "jni/AndroidCommon/AndroidCommon.h"
#include "jni/RomM/RomMStream.h"

namespace
{
// Attempts at the JSON two-call contract before giving up; data changing between the size query
// and the copy is the only reason a retry is needed.
constexpr int JSON_ATTEMPTS = 4;
std::mutex s_engine_mutex;

template <typename Call>
jstring ReadJson(JNIEnv* env, Call call)
{
  for (int attempt = 0; attempt < JSON_ATTEMPTS; ++attempt)
  {
    size_t required = 0;
    romm_result_t result = call(nullptr, 0, &required);
    if (result != ROMM_OK && result != ROMM_ERROR_BUFFER_TOO_SMALL)
      return nullptr;

    std::string buffer(required, '\0');
    result = call(buffer.data(), buffer.size(), &required);
    if (result == ROMM_OK)
    {
      buffer.resize(std::strlen(buffer.c_str()));
      return ToJString(env, buffer);
    }
    if (result != ROMM_ERROR_BUFFER_TOO_SMALL)
      return nullptr;
  }
  return nullptr;
}

romm_engine_t* Engine()
{
  return RomM::GetEngine();
}

constexpr jint NO_ENGINE = ROMM_ERROR_INVALID_STATE;
}  // namespace

extern "C" {

JNIEXPORT jint JNICALL Java_org_dolphinemu_dolphinemu_romm_RomMNative_initialize(
    JNIEnv* env, jclass, jstring state_dir, jstring platforms_json)
{
  std::lock_guard lock(s_engine_mutex);
  if (RomM::GetEngine())
    return ROMM_OK;

  const std::string directory = GetJString(env, state_dir);
  const std::string platforms = GetJString(env, platforms_json);
  romm_engine_t* engine = nullptr;
  const romm_result_t result = romm_engine_create(directory.c_str(), platforms.c_str(), &engine);
  if (result != ROMM_OK)
    return result;

  RomM::InstallEngine(engine);
  return ROMM_OK;
}

JNIEXPORT jint JNICALL Java_org_dolphinemu_dolphinemu_romm_RomMNative_setCaBundle(JNIEnv* env,
                                                                                   jclass,
                                                                                   jstring pem)
{
  const std::string bundle = GetJString(env, pem);
  return romm_android_set_ca_bundle(bundle.data(), bundle.size());
}

JNIEXPORT jintArray JNICALL
Java_org_dolphinemu_dolphinemu_romm_RomMNative_probeProtocol(JNIEnv* env, jclass, jstring server)
{
  romm_protocol_status_t status = ROMM_PROTOCOL_UNAVAILABLE;
  const romm_result_t result =
      romm_engine_probe_protocol(GetJString(env, server).c_str(), &status);
  const jint values[] = {result, status};
  jintArray array = env->NewIntArray(2);
  env->SetIntArrayRegion(array, 0, 2, values);
  return array;
}

JNIEXPORT jint JNICALL Java_org_dolphinemu_dolphinemu_romm_RomMNative_configureSession(
    JNIEnv* env, jclass, jstring server, jstring username, jstring password, jboolean allow_http)
{
  romm_engine_t* const engine = Engine();
  if (!engine)
    return NO_ENGINE;
  return romm_engine_configure_session(engine, GetJString(env, server).c_str(),
                                       GetJString(env, username).c_str(),
                                       GetJString(env, password).c_str(), allow_http ? 1 : 0);
}

JNIEXPORT jint JNICALL Java_org_dolphinemu_dolphinemu_romm_RomMNative_forgetConnection(JNIEnv*,
                                                                                        jclass)
{
  romm_engine_t* const engine = Engine();
  return engine ? romm_engine_forget_connection(engine) : NO_ENGINE;
}

JNIEXPORT jint JNICALL Java_org_dolphinemu_dolphinemu_romm_RomMNative_connect(JNIEnv*, jclass,
                                                                               jboolean synchronize)
{
  romm_engine_t* const engine = Engine();
  return engine ? romm_engine_connect(engine, synchronize ? 1 : 0) : NO_ENGINE;
}

JNIEXPORT jint JNICALL Java_org_dolphinemu_dolphinemu_romm_RomMNative_prefetchFile(JNIEnv*, jclass,
                                                                                    jlong file_id)
{
  RomM::SetPlayedFile(static_cast<u64>(file_id));
  romm_engine_t* const engine = Engine();
  return engine ? romm_engine_prefetch_file(engine, static_cast<romm_file_id_t>(file_id)) :
                  NO_ENGINE;
}

JNIEXPORT jint JNICALL Java_org_dolphinemu_dolphinemu_romm_RomMNative_disconnect(JNIEnv*, jclass)
{
  romm_engine_t* const engine = Engine();
  return engine ? romm_engine_disconnect(engine) : NO_ENGINE;
}

JNIEXPORT jintArray JNICALL Java_org_dolphinemu_dolphinemu_romm_RomMNative_refreshCatalog(
    JNIEnv* env, jclass, jboolean reuse_staged)
{
  romm_engine_t* const engine = Engine();
  int published = 0;
  const romm_result_t result =
      engine ? romm_engine_refresh_catalog(engine, reuse_staged ? 1 : 0, &published) : NO_ENGINE;
  const jint values[] = {result, published};
  jintArray array = env->NewIntArray(2);
  env->SetIntArrayRegion(array, 0, 2, values);
  return array;
}

JNIEXPORT jstring JNICALL Java_org_dolphinemu_dolphinemu_romm_RomMNative_listFiles(JNIEnv* env,
                                                                                    jclass)
{
  romm_engine_t* const engine = Engine();
  if (!engine)
    return nullptr;
  return ReadJson(env, [engine](char* buffer, size_t capacity, size_t* required) {
    return romm_engine_list_files(engine, buffer, capacity, required);
  });
}

JNIEXPORT void JNICALL Java_org_dolphinemu_dolphinemu_romm_RomMNative_setKnownFiles(
    JNIEnv* env, jclass, jobjectArray paths, jlongArray sizes)
{
  const std::vector<std::string> path_values = JStringArrayToVector(env, paths);
  if (env->GetArrayLength(sizes) != jsize(path_values.size()))
    return;

  std::unordered_map<u64, RomM::KnownFile> known;
  known.reserve(path_values.size());
  jlong* const size_values = env->GetLongArrayElements(sizes, nullptr);
  for (size_t i = 0; i < path_values.size(); ++i)
  {
    if (const std::optional<u64> id = RomM::ParseFileId(path_values[i]))
      known.emplace(*id, RomM::KnownFile{path_values[i], u64(size_values[i])});
  }
  env->ReleaseLongArrayElements(sizes, size_values, JNI_ABORT);

  RomM::SetKnownFiles(std::move(known));
}

JNIEXPORT jlongArray JNICALL
Java_org_dolphinemu_dolphinemu_romm_RomMNative_takeOpenedFileIds(JNIEnv* env, jclass)
{
  const std::vector<u64> ids = RomM::TakeOpenedFileIds();
  const std::vector<jlong> values(ids.begin(), ids.end());
  jlongArray result = env->NewLongArray(jsize(values.size()));
  env->SetLongArrayRegion(result, 0, jsize(values.size()), values.data());
  return result;
}

JNIEXPORT jstring JNICALL Java_org_dolphinemu_dolphinemu_romm_RomMNative_getSettings(JNIEnv* env,
                                                                                      jclass)
{
  romm_engine_t* const engine = Engine();
  if (!engine)
    return nullptr;
  return ReadJson(env, [engine](char* buffer, size_t capacity, size_t* required) {
    return romm_engine_get_settings(engine, buffer, capacity, required);
  });
}

JNIEXPORT jint JNICALL Java_org_dolphinemu_dolphinemu_romm_RomMNative_setSettings(JNIEnv* env,
                                                                                  jclass,
                                                                                  jstring json)
{
  romm_engine_t* const engine = Engine();
  return engine ? romm_engine_set_settings(engine, GetJString(env, json).c_str()) : NO_ENGINE;
}

JNIEXPORT jstring JNICALL Java_org_dolphinemu_dolphinemu_romm_RomMNative_stats(JNIEnv* env, jclass)
{
  romm_engine_t* const engine = Engine();
  if (!engine)
    return nullptr;
  return ReadJson(env, [engine](char* buffer, size_t capacity, size_t* required) {
    return romm_engine_stats(engine, buffer, capacity, required);
  });
}

JNIEXPORT jstring JNICALL Java_org_dolphinemu_dolphinemu_romm_RomMNative_resultString(JNIEnv* env,
                                                                                       jclass,
                                                                                       jint result)
{
  return ToJString(env, romm_result_string(result));
}

JNIEXPORT jstring JNICALL Java_org_dolphinemu_dolphinemu_romm_RomMNative_version(JNIEnv* env,
                                                                                 jclass)
{
  return ToJString(env, romm_version_string());
}
}
