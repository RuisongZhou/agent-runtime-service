package com.kylinos.ai.capability.spi;

parcelable JobRef {
    String jobId;
    /** Capability of the same Service that reports the job. */
    String queryCapability;
}
