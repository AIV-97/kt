# ... existing code ...

# 2. Library Broadcast & CoreAudio-Grade Live Streaming (Baru)

add_library(

        fras_broadcast_engine

        SHARED

        fras_broadcast_engine.cpp

)



# 3. Library Direct Hi-Res USB & Hardware DAC 64-Bit Engine (Baru)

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