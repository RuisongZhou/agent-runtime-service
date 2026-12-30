package com.kylinos.ai.capability.spi;

/** Separate Binder object from events so releases never queue behind them. */
oneway interface IRuntimeControlCallback {
    /** Only for releases that happen after the terminal callback of the owning invocation. */
    void onResourceReleased(String holdId);
}
