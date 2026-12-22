package dev.moss.runtime.spi;

import dev.moss.runtime.spi.ServiceEvent;

oneway interface IRuntimeEventCallback {
    void onEvent(in ServiceEvent event);
}
