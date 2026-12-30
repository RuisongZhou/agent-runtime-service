package com.kylinos.ai.capability.api;

import com.kylinos.ai.capability.api.ConnectResult;
import com.kylinos.ai.capability.api.IRuntimeClientCallback;
import com.kylinos.ai.capability.api.IRuntimeEventReceiver;

/** Entry point for callers on the Android host. Messages are the UTF-8 JSON envelopes in contract/wire. */
interface IRuntime {
    ConnectResult connect(in byte[] hello, IRuntimeClientCallback callback, IRuntimeEventReceiver events);
}
