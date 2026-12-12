# For more information about using CMake with Android Studio, read the
# documentation: https://d.android.com/studio/projects/add-native-code.html

# Sets the minimum version of CMake required to build the native library.

cmake_minimum_required(VERSION 3.22.1)

set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -ffunction-sections -fdata-sections -Ofast -ftree-vectorize -DDEBUG")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -ffunction-sections -fdata-sections -Ofast -ftree-vectorize -DDEBUG")

# Declares and names the project.
project(lightningdsplib LANGUAGES C)
project(lightningdsp-wrapper LANGUAGES CXX)

# The Rust cdylib is built for each selected Android ABI by Gradle before
# externalNativeBuild configures this project. Keep its location explicit so
# local and CI builds use the same generated artifacts.
if(NOT DEFINED LDSP_RUST_ANDROID_LIB_DIR OR NOT DEFINED LDSP_RUST_INCLUDE_DIR)
    message(FATAL_ERROR "LDSP_RUST_ANDROID_LIB_DIR and LDSP_RUST_INCLUDE_DIR must be supplied by Gradle")
endif()

include(libjdspimptoolbox/CMakeLists.txt)
include(liblightningdsp-wrapper/CMakeLists.txt)

file(GLOB_RECURSE VENDORED_DSP_SOURCE_FILES CONFIGURE_DEPENDS
        ${CMAKE_CURRENT_LIST_DIR}/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp/*.c
        ${CMAKE_CURRENT_LIST_DIR}/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp/*.h)

add_library( # Sets the name of the library.
        lightningdsplib

        # Sets the library as a shared library.
        SHARED

        # Provides a relative path to your source file(s).
        ${VENDORED_DSP_SOURCE_FILES}
        EELStdOutExtension.c
        EELStdOutExtension.h)

target_compile_options(lightningdsplib PRIVATE -O2)
target_compile_options(lightningdsplib PRIVATE -std=gnu11)
target_include_directories(lightningdsplib PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp/)

find_library( # Sets the name of the path variable.
        log-lib

        # Specifies the name of the NDK library that
        # you want CMake to locate.
        log)

target_link_libraries( # Specifies the target library.
        lightningdsplib

        # Links the target library to the log library
        # included in the NDK.
        ${log-lib})

# Loaded only through the root flavor's explicitly scoped Xposed entrypoint.
option(LDSP_BUILD_AAUDIO_COMPAT "Build the optional Xposed AAudio compatibility hook" OFF)
if(LDSP_BUILD_AAUDIO_COMPAT)
    add_library(ldsp_aaudio_compat SHARED aaudio-compat/aaudio_compat.cpp)
    target_compile_features(ldsp_aaudio_compat PRIVATE cxx_std_17)
    target_compile_options(ldsp_aaudio_compat PRIVATE -fvisibility=hidden -Wall -Wextra -Werror)
    target_link_libraries(ldsp_aaudio_compat PRIVATE log aaudio OpenSLES dl)
endif()
