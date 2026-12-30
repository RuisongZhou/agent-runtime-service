package com.kylinos.ai.capability.api;

oneway interface IRuntimeClientCallback {
    void onResponse(in byte[] response);
    void onProgress(in byte[] progress);
    void onCatalogChanged(String catalogRevision);
    /** The Runtime ended the connection, for example because the user withdrew the access. Nothing follows. */
    void onDisconnected(String reason);
}
