project(lightningdsp-wrapper LANGUAGES CXX)

file(GLOB_RECURSE SOURCE_FILES CONFIGURE_DEPENDS ${CMAKE_CURRENT_LIST_DIR}/*.cpp ${CMAKE_CURRENT_LIST_DIR}/*.h)

add_library( # Sets the name of the library.
        lightningdsp-wrapper

        # Sets the library as a shared library.
        SHARED

        # Provides a relative path to your source file(s).
        ${SOURCE_FILES}
        )

set(LDSP_RUST_LIBRARY "${LDSP_RUST_ANDROID_LIB_DIR}/${ANDROID_ABI}/liblightningdsp.so")
if(NOT EXISTS "${LDSP_RUST_LIBRARY}")
    message(FATAL_ERROR "Rust Android FFI library missing for ${ANDROID_ABI}: ${LDSP_RUST_LIBRARY}")
endif()
add_library(lightningdsp-rust SHARED IMPORTED GLOBAL)
set_target_properties(lightningdsp-rust PROPERTIES IMPORTED_LOCATION "${LDSP_RUST_LIBRARY}")


find_library( # Sets the name of the path variable.
        log-lib

        # Specifies the name of the NDK library that
        # you want CMake to locate.
        log)

target_include_directories(lightningdsp-wrapper PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp/)
target_include_directories(lightningdsp-wrapper PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/libjdspimptoolbox/main)
target_include_directories(lightningdsp-wrapper PRIVATE ${LDSP_RUST_INCLUDE_DIR})
# Link the LightningDSP DSP core with the wrapper library.
target_link_libraries( # Specifies the target library.
        lightningdsp-wrapper
        ldspimprestoolbox
        lightningdsplib
        lightningdsp-rust

        # Links the target library to the log library
        # included in the NDK.
        ${log-lib})
