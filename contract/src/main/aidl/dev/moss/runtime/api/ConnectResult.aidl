package dev.moss.runtime.api;

import dev.moss.runtime.api.IRuntimeConnection;

parcelable ConnectResult {
    /** Null when the connection was refused. */
    @nullable IRuntimeConnection connection;
    /** welcome body, or an error body when refused. */
    byte[] message;
}
