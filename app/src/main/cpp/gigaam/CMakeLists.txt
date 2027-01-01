cmake_minimum_required(VERSION 3.18)
project(mytts_gigaam C)
set(CMAKE_C_STANDARD 11)
add_library(mytts_gigaam SHARED gigaam.c jni.c)
# Без оптимизации движок непригоден.
target_compile_options(mytts_gigaam PRIVATE -O3 -ffp-contract=fast -fvisibility=hidden)
target_link_libraries(mytts_gigaam m)
target_link_options(mytts_gigaam PRIVATE "-Wl,-z,max-page-size=16384")
