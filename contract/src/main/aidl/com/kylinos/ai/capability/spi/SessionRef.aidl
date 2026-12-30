package com.kylinos.ai.capability.spi;

/** A business context kept by the Service. Unrelated to the Harness sessionId. */
parcelable SessionRef {
    String id;
    @nullable String closeCapability;
    /** 0 when the Service does not announce an expiry. */
    long expiresAtEpochMillis;
}
