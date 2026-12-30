package com.kylinos.ai.capability.spi;

parcelable SubscriptionRef {
    String subscriptionId;
    @nullable String closeCapability;
    /** 0 when the Service does not announce an expiry. */
    long expiresAtEpochMillis;
}
