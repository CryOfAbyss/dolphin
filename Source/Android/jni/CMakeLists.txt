add_library(main SHARED
  AchievementAdapter.cpp
  ActivityTracker.cpp
  Cheats/ARCheat.cpp
  Cheats/Cheats.h
  Cheats/GeckoCheat.cpp
  Cheats/GraphicsMod.cpp
  Cheats/GraphicsModGroup.cpp
  Cheats/PatchCheat.cpp
  Config/ConfigChangedCallback.cpp
  Config/NativeConfig.cpp
  Config/PostProcessing.cpp
  GameList/GameFile.cpp
  GameList/GameFile.h
  GameList/GameFileCache.cpp
  GpuDriver.cpp
  HotkeyScheduler.cpp
  HotkeyScheduler.h
  InfinityConfig.cpp
  Input/Control.cpp
  Input/Control.h
  Input/ControlGroup.cpp
  Input/ControlGroup.h
  Input/ControlReference.cpp
  Input/ControlReference.h
  Input/CoreDevice.cpp
  Input/CoreDevice.h
  Input/EmulatedController.cpp
  Input/EmulatedController.h
  Input/InputDetector.cpp
  Input/InputOverrider.cpp
  Input/MappingCommon.cpp
  Input/NumericSetting.cpp
  Input/NumericSetting.h
  NetPlay/Netplay.cpp
  NetPlay/NetPlayUICallbacks.cpp
  NetPlay/NetPlayUICallbacks.h
  MainAndroid.cpp
  RiivolutionPatches.cpp
  SkylanderConfig.cpp
  WiiUtils.cpp
)

target_link_libraries(main
PRIVATE
  androidcommon
  common
  core
  inputcommon
  uicommon
)

target_link_libraries(main
PRIVATE
  android
  log
  "-Wl,--no-warn-mismatch"
  "-Wl,--whole-archive"
  "-Wl,--no-whole-archive"
)

target_include_directories(main
PRIVATE
    ${CMAKE_SOURCE_DIR}/Externals/libadrenotools/include
    ${CMAKE_SOURCE_DIR}/Externals/VulkanMemoryAllocator/include
)

# CryOfAbyssTEAM: upstream staged Data/Sys into src/main/assets/Sys with a
# configure-time file(COPY ...) here. That raced this fork's stageSysAssets
# Gradle task (app/build.gradle.kts), which stages the same tree into
# build/generated/sysAssets as a registered assets source dir: whenever the
# CMake configure ran before mergeAssets, the merged assets contained every
# Sys file twice and AGP failed the build with "Duplicate resources"
# (CI run #18). The Gradle staging is now the single Sys staging path (it is
# wired into preBuild, so it always runs before assets are merged); do not
# re-add a second copy here.

set(CPACK_PACKAGE_EXECUTABLES ${CPACK_PACKAGE_EXECUTABLES} main)

add_subdirectory(AndroidCommon)
