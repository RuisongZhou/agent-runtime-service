package dev.moss.runtime.spi;

parcelable InvokeRequest {
    /** Assigned by the Runtime, unique across callers. Correlates callbacks and cancellation. */
    String invocationId;
    /** The caller's request ID, for diagnostics only. */
    String requestId;
    String spiVersion;
    /** Confirmed by the host. Never copied from the request. */
    String callerId;
    @nullable String sessionId;
    @nullable String projectId;
    String capabilityId;
    String capabilityVersion;
    @nullable String idempotencyKey;
    /** Wall clock deadline of this call. An accepted job is not bound by it. */
    long deadlineEpochMillis;
    /** Present when the capability declares an exclusive resource. */
    @nullable String holdId;
    String encoding;
    byte[] payload;
}
