package dev.moss.runtime.api;

import android.os.ParcelFileDescriptor;

/**
 * Entry point for the system component that hosts virtual machines. It hands over a connected
 * stream (for example a vsock obtained from AVF) together with the guest identity it vouches for.
 */
interface IGuestChannels {
    void attach(String guestId, in ParcelFileDescriptor channel);
}
