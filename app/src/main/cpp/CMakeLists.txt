cmake_minimum_required(VERSION 3.22.1)
project(tun2socks C)

set(CMAKE_C_STANDARD 11)

file(GLOB_RECURSE HEV_SRC CONFIGURE_DEPENDS
  ${CMAKE_CURRENT_SOURCE_DIR}/hev-socks5-tunnel/src/*.c
  ${CMAKE_CURRENT_SOURCE_DIR}/hev-socks5-tunnel/third-part/*.c)
list(FILTER HEV_SRC EXCLUDE REGEX "(win32|wintun|test|example)")

file(GLOB_RECURSE HEV_HDR CONFIGURE_DEPENDS
  ${CMAKE_CURRENT_SOURCE_DIR}/hev-socks5-tunnel/*.h)
list(FILTER HEV_HDR EXCLUDE REGEX "(win32|wintun|test|example)")

set(HEV_INC "")
foreach(h ${HEV_HDR})
  get_filename_component(d ${h} DIRECTORY)
  list(APPEND HEV_INC ${d})
endforeach()
list(REMOVE_DUPLICATES HEV_INC)

add_library(tun2socks SHARED tun2socks_jni.c ${HEV_SRC})
target_include_directories(tun2socks PRIVATE ${HEV_INC})
target_compile_options(tun2socks PRIVATE -w)

find_library(log-lib log)
target_link_libraries(tun2socks ${log-lib})
