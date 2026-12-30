package com.kylinos.ai.capability.spi;

import com.kylinos.ai.capability.spi.ServiceEvent;

oneway interface IRuntimeEventCallback {
    void onEvent(in ServiceEvent event);
}
