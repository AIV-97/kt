cmake_minimum_required(VERSION 3.22.1)



project("fras_dsp_native" LANGUAGES CXX)



set(CMAKE_CXX_STANDARD 17)

set(CMAKE_CXX_STANDARD_REQUIRED ON)



# Optimasi performa DSP tingkat maksimal (-O3, auto-vectorization, fast-math)

set(CMAKE_CXX_FLAGS_RELEASE "${CMAKE_CXX_FLAGS_RELEASE} -O3 -ffast-math -fvisibility=hidden")

set(CMAKE_CXX_FLAGS_DEBUG "${CMAKE_CXX_FLAGS_DEBUG} -O2 -ffast-math")



# 1. Library Core 31-Band Graphic EQ & Analog Tube

add_library(

        fras_dsp_native

        SHARED

        fras_dsp_native.cpp

)



# 2. Library Broadcast & CoreAudio-Grade Live Streaming

add_library(

        fras_broadcast_engine

        SHARED

        fras_broadcast_engine.cpp

)



# 3. Library Direct Hi-Res USB & Hardware DAC 64-Bit Engine

add_library(

        fras_hires_dac_engine

        SHARED

        fras_hires_dac_engine.cpp

)



find_library(

        log-lib

        log

)



target_link_libraries(

        fras_dsp_native

        ${log-lib}

)



target_link_libraries(

        fras_broadcast_engine

        ${log-lib}

)



target_link_libraries(

        fras_hires_dac_engine

        ${log-lib}

)
