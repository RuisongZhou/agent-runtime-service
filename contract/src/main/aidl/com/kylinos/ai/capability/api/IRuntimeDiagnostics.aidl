package com.kylinos.ai.capability.api;

interface IRuntimeDiagnostics {
    @nullable String getSnapshot(int schemaVersion);
}
