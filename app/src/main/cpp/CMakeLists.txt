cmake_minimum_required(VERSION 3.22.1)
project(zsnative C)
add_library(zsnative SHARED zsnative.c)
# Bit-identical to the Java code: no fused multiply-add, no fast-math.
target_compile_options(zsnative PRIVATE -O3 -ffp-contract=off -fno-fast-math -Wall)
target_link_libraries(zsnative m)
