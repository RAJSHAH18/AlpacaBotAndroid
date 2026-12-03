cmake_minimum_required(VERSION 3.22.1)
project("alpacasolver" LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(alpacasolver SHARED
    solver_engine.cpp
    jni_bridge.cpp
)

target_compile_options(alpacasolver PRIVATE
    -O3
    -DNDEBUG
    -fomit-frame-pointer
    -funroll-loops
    -Wall
    -Wextra
)

find_library(log-lib log)

target_link_libraries(alpacasolver
    ${log-lib}
)
