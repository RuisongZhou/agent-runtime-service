package dev.moss.runtime.spi;

import dev.moss.runtime.spi.CancelResult;

oneway interface ICancelCallback {
    void onCancelResult(in CancelResult result);
}
