package com.kylinos.ai.capability.spi;

import com.kylinos.ai.capability.spi.InvokeError;
import com.kylinos.ai.capability.spi.InvokeResult;
import com.kylinos.ai.capability.spi.ProgressEvent;

/** At most one terminal callback (onComplete or onError) is accepted per invocation. */
oneway interface ICapabilityCallback {
    void onProgress(in ProgressEvent event);
    void onComplete(in InvokeResult result);
    void onError(in InvokeError error);
}
