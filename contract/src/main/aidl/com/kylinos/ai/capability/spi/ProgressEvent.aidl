package com.kylinos.ai.capability.spi;

parcelable ProgressEvent {
    String invocationId;
    long sequence;
    String encoding;
    byte[] data;
}
