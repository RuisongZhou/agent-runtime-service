package com.kylinos.ai.capability.api;

/** Separate Binder object so that business events do not delay responses. */
oneway interface IRuntimeEventReceiver {
    void onEvent(in byte[] event);
    void onSubscriptionClosed(in byte[] notice);
}
