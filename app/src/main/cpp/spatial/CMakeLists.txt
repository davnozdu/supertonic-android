cmake_minimum_required(VERSION 3.18)
project(mytts_spatial C)
# STEAM_AUDIO_DIR: the unpacked Steam Audio SDK (tools/prepare_steam_audio_runtime.sh).
add_library(phonon SHARED IMPORTED)
set_target_properties(phonon PROPERTIES IMPORTED_LOCATION ${PHONON_LIB})
add_library(mytts_spatial SHARED spatial.c jni.c)
target_include_directories(mytts_spatial PRIVATE ${STEAM_AUDIO_DIR}/include)
target_compile_options(mytts_spatial PRIVATE -O2 -fvisibility=hidden)
target_link_libraries(mytts_spatial phonon m)
