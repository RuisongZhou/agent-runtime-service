package com.kylinos.ai.capability.spi;

import com.kylinos.ai.capability.spi.JobRef;
import com.kylinos.ai.capability.spi.SessionRef;
import com.kylinos.ai.capability.spi.SubscriptionRef;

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
