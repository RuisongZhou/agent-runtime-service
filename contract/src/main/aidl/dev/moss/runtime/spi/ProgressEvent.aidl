package dev.moss.runtime.spi;

parcelable ProgressEvent {
    String invocationId;
    long sequence;
    String encoding;
    byte[] data;
}
