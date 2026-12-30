package com.kylinos.ai.capability.spi;

import com.kylinos.ai.capability.spi.CapabilityDescriptor;

/** What the running Service actually provides, compared with the static declaration on bind. */
parcelable ServiceDescriptor {
    String serviceId;
    String serviceVersion;
    String spiVersion;
    CapabilityDescriptor[] capabilities;
}
