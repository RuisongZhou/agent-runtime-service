package dev.moss.runtime.api;

interface IRuntimeDiagnostics {
    @nullable String getSnapshot(int schemaVersion);
}
