package dev.moss.runtime.spi;

/** Whether cancellation was accepted. The final state is reported separately. */
parcelable CancelResult {
    String requestId;
    boolean accepted;
    @nullable String reason;
}
