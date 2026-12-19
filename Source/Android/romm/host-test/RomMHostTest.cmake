# RomM: end-to-end streaming test for desktop builds. Enabled by passing -DROMM_HOST_PREFIX=<dir>,
# where <dir> is an install prefix of a desktop RomM-On-Demand build (see README.md here).

find_package(RomM CONFIG REQUIRED PATHS ${ROMM_HOST_PREFIX} NO_DEFAULT_PATH)

set(ROMM_KIT_NATIVE ${PROJECT_SOURCE_DIR}/Externals/RomM-On-Demand/android/native)
add_dolphin_test(RomMStreamTest
  ${CMAKE_CURRENT_LIST_DIR}/RomMQuitTest.cpp
  ${CMAKE_CURRENT_LIST_DIR}/RomMStreamTest.cpp
  ${PROJECT_SOURCE_DIR}/Source/Android/jni/RomM/RomMDolphin.cpp
  ${ROMM_KIT_NATIVE}/RomMEngine.cpp
  ${ROMM_KIT_NATIVE}/RomMLaunch.cpp
  ${ROMM_KIT_NATIVE}/RomMStreamStats.cpp
  ${ROMM_KIT_NATIVE}/RomMWait.cpp
)
target_include_directories(RomMStreamTest PRIVATE
  ${PROJECT_SOURCE_DIR}/Source/Android
  ${PROJECT_SOURCE_DIR}/Externals/picojson
  ${ROMM_KIT_NATIVE}
  ${PROJECT_SOURCE_DIR}/Externals/RomM-On-Demand/tests
)
target_link_libraries(RomMStreamTest PUBLIC RomM::romm)
# The made-up server reports a failed start with an exception.
set_source_files_properties(${CMAKE_CURRENT_LIST_DIR}/RomMQuitTest.cpp PROPERTIES COMPILE_OPTIONS -fexceptions)
