cmake_minimum_required(VERSION 3.18)
project(lanlink C)

set(CMAKE_C_STANDARD 11)

add_library(lanlink SHARED
        lanlink.c
        sha256.c
        aes.c
        glass.c)

target_compile_options(lanlink PRIVATE
        -O2
        -ffunction-sections
        -fdata-sections
        -Wall
        -Wextra
        -Wno-unused-parameter)

target_link_options(lanlink PRIVATE -Wl,--gc-sections)

find_library(log-lib log)
target_link_libraries(lanlink ${log-lib} android)