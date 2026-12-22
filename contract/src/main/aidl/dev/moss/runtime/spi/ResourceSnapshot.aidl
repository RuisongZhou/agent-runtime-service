package dev.moss.runtime.spi;

import dev.moss.runtime.spi.ResourceHold;

parcelable ResourceSnapshot {
    /** False while the Service cannot yet vouch for old jobs or external activities. */
    boolean ready;
    ResourceHold[] holds;
}
