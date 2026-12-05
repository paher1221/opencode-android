cmake_minimum_required(VERSION 3.22.1)
project(pty C)

add_library(pty SHARED pty.c)
target_compile_options(pty PRIVATE -Wall -Wextra)
find_library(log-lib log)
target_link_libraries(pty ${log-lib})
