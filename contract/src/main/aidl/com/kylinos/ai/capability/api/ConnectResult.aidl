package com.kylinos.ai.capability.api;

import com.kylinos.ai.capability.api.IRuntimeConnection;

parcelable ConnectResult {
    /** Null when the connection was refused. */
    @nullable IRuntimeConnection connection;
    /** welcome body, or an error body when refused. */
    byte[] message;
}
