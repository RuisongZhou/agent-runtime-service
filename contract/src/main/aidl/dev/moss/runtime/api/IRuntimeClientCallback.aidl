package dev.moss.runtime.api;

oneway interface IRuntimeClientCallback {
    void onResponse(in byte[] response);
    void onProgress(in byte[] progress);
    void onCatalogChanged(String catalogRevision);
}
