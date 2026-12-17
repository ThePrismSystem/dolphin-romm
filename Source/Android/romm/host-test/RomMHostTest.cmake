# RomM: end-to-end streaming test for desktop builds. Enabled by passing -DROMM_HOST_PREFIX=<dir>,
# where <dir> is an install prefix of a desktop RomM-On-Demand build (see README.md here).

find_package(RomM CONFIG REQUIRED PATHS ${ROMM_HOST_PREFIX} NO_DEFAULT_PATH)

add_dolphin_test(RomMStreamTest
  ${CMAKE_CURRENT_LIST_DIR}/RomMStreamTest.cpp
  ${CMAKE_CURRENT_LIST_DIR}/RomMStreamStatsTest.cpp
  ${PROJECT_SOURCE_DIR}/Source/Android/jni/RomM/RomMStream.cpp
  ${PROJECT_SOURCE_DIR}/Source/Android/jni/RomM/RomMStreamStats.cpp
)
target_include_directories(RomMStreamTest PRIVATE
  ${PROJECT_SOURCE_DIR}/Source/Android
  ${PROJECT_SOURCE_DIR}/Externals/picojson
)
target_link_libraries(RomMStreamTest PUBLIC RomM::romm)
