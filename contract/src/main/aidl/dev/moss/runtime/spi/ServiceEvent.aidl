package dev.moss.runtime.spi;

import dev.moss.runtime.spi.IEventCredit;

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
