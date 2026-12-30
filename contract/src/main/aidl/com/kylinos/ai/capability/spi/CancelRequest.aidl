package com.kylinos.ai.capability.spi;

/** Exactly one of invocationId, jobId and subscriptionId is set. */
parcelable CancelRequest {
    String requestId;
    String callerId;
    @nullable String sessionId;
    @nullable String projectId;
    @nullable String invocationId;
    @nullable String jobId;
    /** Sent by the Runtime when the subscriber is gone. Clients unsubscribe through a capability. */
    @nullable String subscriptionId;
}
