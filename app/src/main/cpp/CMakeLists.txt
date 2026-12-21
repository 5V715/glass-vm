cmake_minimum_required(VERSION 3.22)
project(glassvm C)
add_library(glassvm SHARED framebuffer.c)
target_include_directories(glassvm PRIVATE ${CMAKE_SOURCE_DIR}/../../../../guest/present)
target_compile_options(glassvm PRIVATE -O2 -Wall -Wextra -Werror)
# Phones may use 16 KB memory pages.
target_link_options(glassvm PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(glassvm android log)
