package com.kylinos.ai.capability.spi;

import com.kylinos.ai.capability.spi.AttachedFile;

parcelable InvokeRequest {
    /** Assigned by the Runtime, unique across callers. Correlates callbacks and cancellation. */
    String invocationId;
    /** The caller's request ID, for diagnostics only. */
    String requestId;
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
    /** Optional display text at connect time. Android labels and agent names are untrusted, may collide
     * or change, and never grant access. Use callerId alone for ownership. Null on older hosts. */
    @nullable String callerName;
    /** Android package verified by the host for this connection, if available. For display only.
     * Independent of the name, including for paired agents. No package is inferred for guests. */
    @nullable String callerPackageName;
    /** True only for a nonempty name from an approved pairing. False for an app label or no name.
     * False does not authenticate the label. */
    boolean callerNameSelfReported;
    /**
     * Files the caller hands over with this call, at most 8. The host has checked the names, the kind of file and
     * the access mode. The Service checks that they fit the parameters marked with "x-file".
     */
    @nullable AttachedFile[] files;
}
