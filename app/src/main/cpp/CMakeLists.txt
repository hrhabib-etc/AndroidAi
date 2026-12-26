cmake_minimum_required(VERSION 3.22.1)
project(androidai_llama C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Real engine when the llama.cpp sources are present (scripts/fetch-llama.sh
# clones the pinned tag b13723 into ./llama.cpp), otherwise a tiny stub
# library exposing the same JNI surface so the app always builds/runs.
if(EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/CMakeLists.txt)
    message(STATUS "AndroidAi: building with vendored llama.cpp")

    set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
    # Let the NDK toolchain pick the arch flags; never -march=native (the
    # build machine CPU is not the phone CPU).
    set(GGML_NATIVE OFF CACHE BOOL "" FORCE)

    add_subdirectory(llama.cpp)

    add_library(androidai_llama SHARED llama_jni.cpp)
    target_link_libraries(androidai_llama PRIVATE llama log)
    target_compile_options(androidai_llama PRIVATE -O3)
else()
    message(WARNING "AndroidAi: llama.cpp sources not found under cpp/llama.cpp - building STUB engine. Run scripts/fetch-llama.sh for real on-device inference.")
    add_library(androidai_llama SHARED stub_jni.cpp)
    target_link_libraries(androidai_llama PRIVATE log)
    target_compile_options(androidai_llama PRIVATE -O3)
endif()
