package dev.moss.runtime.spi;

import dev.moss.runtime.spi.CapabilityDescriptor;

/** What the running Service actually provides, compared with the static declaration on bind. */
parcelable ServiceDescriptor {
    String serviceId;
    String serviceVersion;
    String spiVersion;
    CapabilityDescriptor[] capabilities;
}
