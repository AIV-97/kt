cmake_minimum_required(VERSION 3.22.1)

project("fras_dsp_native" LANGUAGES CXX)



set(CMAKE_CXX_STANDARD 17)

set(CMAKE_CXX_STANDARD_REQUIRED ON)



# Optimasi performa DSP tingkat maksimal (-O3, auto-vectorization, fast-math)

set(CMAKE_CXX_FLAGS_RELEASE "${CMAKE_CXX_FLAGS_RELEASE} -O3 -ffast-math -fvisibility=hidden")

set(CMAKE_CXX_FLAGS_DEBUG "${CMAKE_CXX_FLAGS_DEBUG} -O2 -ffast-math")



add_library(

        fras_dsp_native

        SHARED

        fras_dsp_native.cpp

)



find_library(

        log-lib

        log

)



target_link_libraries(

        fras_dsp_native

        ${log-lib}

)