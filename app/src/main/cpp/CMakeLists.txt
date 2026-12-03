cmake_minimum_required(VERSION 3.22)
project(tun2socks C)

set(HEV ${CMAKE_CURRENT_SOURCE_DIR}/hev-socks5-tunnel)

file(GLOB_RECURSE HEV_SRC
    ${HEV}/src/*.c
    ${HEV}/third-part/*.c)
list(FILTER HEV_SRC EXCLUDE REGEX "(wintun|win32|test|example)")

file(GLOB HEV_THIRD_DIRS LIST_DIRECTORIES true ${HEV}/third-part/*)

add_library(tun2socks SHARED tun2socks_jni.c ${HEV_SRC})

target_include_directories(tun2socks PRIVATE
    ${HEV}/src
    ${HEV}/third-part
    ${HEV_THIRD_DIRS})

target_compile_definitions(tun2socks PRIVATE _GNU_SOURCE)
target_link_libraries(tun2socks log)
