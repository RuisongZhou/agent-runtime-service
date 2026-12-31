package com.kylinos.ai.capability.api;

import android.os.ParcelFileDescriptor;

/**
 * Entry point for the system component that hosts virtual machines. It hands over a connected
 * stream (for example a vsock it accepted from the Guest Bridge) together with the guest identity it
 * vouches for.
 *
 * Close your own copy of the descriptor once attach returned, or when it failed. The stream ends for
 * the guest only when every copy is closed, and the Bridge connects again by itself.
 *
 * Stay bound while the machine runs. The binding keeps the Runtime from being cached or frozen when it
 * is not installed as a persistent system app.
 */
interface IGuestChannels {
    void attach(String guestId, in ParcelFileDescriptor channel);
}
