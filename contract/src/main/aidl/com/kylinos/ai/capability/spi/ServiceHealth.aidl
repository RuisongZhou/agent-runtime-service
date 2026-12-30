package com.kylinos.ai.capability.spi;

parcelable ServiceHealth {
    /** ready, busy, not_ready or failed. */
    String status;
    @nullable String detail;
}
