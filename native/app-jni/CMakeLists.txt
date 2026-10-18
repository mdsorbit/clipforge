# JNI bridge for whisper.cpp (ggml-org/whisper.cpp v1.7.4) on Android arm64-v8a.
#
# Builds whisper.cpp's own CMake tree as static libraries (no tests / examples /
# server), then links this JNI wrapper against the `whisper` target.
#
# This file is referenced from app/build.gradle.kts via externalNativeBuild.cmake.

cmake_minimum_required(VERSION 3.22.1)

project(clipforge_whisper_jni)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# whisper.cpp repo root (this file lives in <repo>/android-jni/).
set(WHISPER_CPP_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../whisper.cpp)

# Trim the whisper.cpp build: library only, static, no extras.
set(WHISPER_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS      OFF CACHE BOOL "" FORCE)

add_subdirectory(${WHISPER_CPP_DIR} whisper_build)

add_library(
    clipforge_whisper
    SHARED
    whisper_jni.cpp
)

target_include_directories(clipforge_whisper PRIVATE
    ${WHISPER_CPP_DIR}/include
    ${WHISPER_CPP_DIR}/ggml/include
)

target_link_libraries(clipforge_whisper PRIVATE
    whisper
    log
    android
)

# 16KB page-size compliance: mandatory for native libraries on Android 15+
# (enforced for apps targeting API 35+, which includes our targetSdk 36).
target_link_options(clipforge_whisper PRIVATE "-Wl,-z,max-page-size=16384")

if(NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    target_compile_options(clipforge_whisper PRIVATE -O3)
    target_link_options(clipforge_whisper PRIVATE "-Wl,--gc-sections")
endif()
