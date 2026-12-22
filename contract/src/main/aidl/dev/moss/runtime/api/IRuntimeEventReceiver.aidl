package dev.moss.runtime.api;

/** Separate Binder object so that business events do not delay responses. */
oneway interface IRuntimeEventReceiver {
    void onEvent(in byte[] event);
    void onSubscriptionClosed(in byte[] notice);
}
