# RomM: stream games from a RomM server through RomM-On-Demand.
# libromm.so is built separately by Source/Android/romm/build-libromm.sh (arm64-v8a only).

set(ROMM_SDK_LIB ${PROJECT_SOURCE_DIR}/Source/Android/romm/sdk/lib/${ANDROID_ABI}/libromm.so)
if(NOT EXISTS ${ROMM_SDK_LIB})
  message(FATAL_ERROR "${ROMM_SDK_LIB} not found. Run Source/Android/romm/build-libromm.sh first.")
endif()

add_library(romm_engine SHARED IMPORTED)
set_target_properties(romm_engine PROPERTIES IMPORTED_LOCATION ${ROMM_SDK_LIB})

target_sources(main PRIVATE
  ${CMAKE_CURRENT_LIST_DIR}/RomMNative.cpp
  ${CMAKE_CURRENT_LIST_DIR}/RomMStream.cpp
  ${CMAKE_CURRENT_LIST_DIR}/RomMStream.h
  ${CMAKE_CURRENT_LIST_DIR}/RomMStreamStats.cpp
  ${CMAKE_CURRENT_LIST_DIR}/RomMStreamStats.h
)
target_include_directories(main PRIVATE ${PROJECT_SOURCE_DIR}/Externals/RomM-On-Demand/include)
target_link_libraries(main PRIVATE romm_engine)
