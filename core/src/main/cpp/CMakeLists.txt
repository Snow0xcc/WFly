cmake_minimum_required(VERSION 3.22.1)
project(wflyhide CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# ShadowHook AAR 通过 Prefab 提供 libshadowhook.so 与 shadowhook.h
find_package(shadowhook REQUIRED CONFIG)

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
    shadowhook::shadowhook
    log
)
