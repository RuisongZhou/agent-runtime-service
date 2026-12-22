package dev.moss.runtime.spi;

import dev.moss.runtime.spi.InvokeError;
import dev.moss.runtime.spi.InvokeResult;
import dev.moss.runtime.spi.ProgressEvent;

/** At most one terminal callback (onComplete or onError) is accepted per invocation. */
oneway interface IAgentCallback {
    void onProgress(in ProgressEvent event);
    void onComplete(in InvokeResult result);
    void onError(in InvokeError error);
}
