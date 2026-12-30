package com.kylinos.ai.capability.spi;

import com.kylinos.ai.capability.spi.IEventCredit;

parcelable ServiceEvent {
    String subscriptionId;
    /** Increases by one per event of a subscription so that gaps are detectable. */
    long sequence;
    @nullable String cursor;
    /** Set on the last event of a subscription (closed, expired or revoked). */
    @nullable String endReason;
    String encoding;
    byte[] data;
    @nullable IEventCredit credit;
}
