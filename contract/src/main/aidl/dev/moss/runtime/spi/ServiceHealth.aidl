package dev.moss.runtime.spi;

parcelable ServiceHealth {
    /** ready, busy, not_ready or failed. */
    String status;
    @nullable String detail;
}
