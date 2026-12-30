package com.kylinos.ai.capability.spi;

import com.kylinos.ai.capability.spi.CancelResult;

oneway interface ICancelCallback {
    void onCancelResult(in CancelResult result);
}
