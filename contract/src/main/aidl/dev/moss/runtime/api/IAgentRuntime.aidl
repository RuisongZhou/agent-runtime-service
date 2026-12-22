package dev.moss.runtime.api;

import dev.moss.runtime.api.ConnectResult;
import dev.moss.runtime.api.IRuntimeClientCallback;
import dev.moss.runtime.api.IRuntimeEventReceiver;

/** Entry point for callers on the Android host. Messages are the UTF-8 JSON envelopes in contract/wire. */
interface IAgentRuntime {
    ConnectResult connect(in byte[] hello, IRuntimeClientCallback callback, IRuntimeEventReceiver events);
}
