cmake_minimum_required(VERSION 3.22.1)
project(wflyhide CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# ShadowHook 在运行时从同模块 APK 的 lib 目录 dlopen，构建期不依赖 CMake Prefab 包
add_library(wflyhide SHARED
    wfly_hide.cpp
)

target_compile_options(wflyhide PRIVATE
    -O2
    -fvisibility=hidden
    -fno-exceptions
    -fno-rtti
    -fstack-protector-strong
    -Wall
    -Wextra
    -Wno-unused-parameter
)

target_link_options(wflyhide PRIVATE
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
)

target_link_libraries(wflyhide PRIVATE
    log
    dl
)
