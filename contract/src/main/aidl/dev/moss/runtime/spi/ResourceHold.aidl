package dev.moss.runtime.spi;

parcelable ResourceHold {
    String resourceId;
    String holdId;
    String callerId;
    String sessionId;
    /** active or reserved. */
    String holdState;
}
