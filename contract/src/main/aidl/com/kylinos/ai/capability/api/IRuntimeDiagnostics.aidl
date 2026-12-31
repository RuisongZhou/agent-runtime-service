package com.kylinos.ai.capability.api;

interface IRuntimeDiagnostics {
    @nullable String getSnapshot(int schemaVersion);

    /**
     * Log entries after a sequence, the oldest first. Sequences grow by one and start again with every
     * instanceId. Null from a Runtime that does not have this method.
     */
    @nullable String getLog(long after);
}
