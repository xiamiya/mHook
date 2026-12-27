cmake_minimum_required(VERSION 3.22.1)
project(mhook_sigbypass VERSION 1.0.0 LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(NOT DEFINED ANDROID_ABI)
    message(FATAL_ERROR "ANDROID_ABI must be set via NDK toolchain")
endif()

add_library(mhook SHARED src/mhook_io.c)

target_include_directories(mhook PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/prebuilt)

set(DOBBY_STATIC_LIB ${CMAKE_CURRENT_SOURCE_DIR}/prebuilt/${ANDROID_ABI}/libdobby.a)

target_link_libraries(mhook PRIVATE
    log
    dl
    atomic
    m
)

# Dobby is C++: link its static lib together with the C++ runtime in one
# --start-group so circular references (dobby <-> libc++) resolve.  Order
# matters with --no-undefined; the group guarantees it.
set(DOBBY_STATIC_LIB ${CMAKE_CURRENT_SOURCE_DIR}/prebuilt/${ANDROID_ABI}/libdobby.a)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(NDK_LIB_TRIPLE aarch64-linux-android)
elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
    set(NDK_LIB_TRIPLE arm-linux-androideabi)
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(NDK_LIB_TRIPLE x86_64-linux-android)
else()
    set(NDK_LIB_TRIPLE i686-linux-android)
endif()
set(CPP_RUNTIME_DIR ${ANDROID_NDK}/toolchains/llvm/prebuilt/windows-x86_64/sysroot/usr/lib/${NDK_LIB_TRIPLE})
target_link_options(mhook PRIVATE
    -Wl,--start-group ${DOBBY_STATIC_LIB} ${CPP_RUNTIME_DIR}/libc++_static.a ${CPP_RUNTIME_DIR}/libc++abi.a -Wl,--end-group
)

if(CMAKE_BUILD_TYPE STREQUAL "Release")
    target_compile_options(mhook PRIVATE -O2 -fvisibility=hidden -fdata-sections -ffunction-sections)
    target_link_options(mhook PRIVATE -Wl,--gc-sections)
endif()

# Android 15+/16 16KB page size alignment (mandatory on API 35+)
target_link_options(mhook PRIVATE
    -Wl,-z,max-page-size=16384
    -Wl,-z,common-page-size=16384
)
