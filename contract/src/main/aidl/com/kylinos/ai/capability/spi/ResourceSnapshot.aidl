package com.kylinos.ai.capability.spi;

import com.kylinos.ai.capability.spi.ResourceHold;

parcelable ResourceSnapshot {
    /** False while the Service cannot yet vouch for old jobs or external activities. */
    boolean ready;
    ResourceHold[] holds;
}
