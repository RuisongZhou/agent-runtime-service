package dev.moss.runtime.spi;

import dev.moss.runtime.spi.JobRef;
import dev.moss.runtime.spi.SessionRef;
import dev.moss.runtime.spi.SubscriptionRef;

parcelable InvokeResult {
    String invocationId;
    /** ok or accepted. accepted requires jobRef. */
    String status;
    @nullable String encoding;
    @nullable byte[] result;
    @nullable JobRef jobRef;
    @nullable SessionRef sessionRef;
    @nullable SubscriptionRef subscriptionRef;
    /** released, reserved or active. Required when the request carried a holdId. */
    @nullable String holdState;
}
