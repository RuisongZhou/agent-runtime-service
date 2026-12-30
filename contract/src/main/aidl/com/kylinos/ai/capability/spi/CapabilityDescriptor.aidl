package com.kylinos.ai.capability.spi;

parcelable CapabilityDescriptor {
    String id;
    String version;
    /** SHA-256 over the canonical declaration including its resolved schemas. */
    String contractDigest;
}
