package com.kylinos.ai.capability.spi;

parcelable ServiceHealth {
    /** ready, busy, not_ready or failed. */
    String status;
    @nullable String detail;
    /**
     * Calls, jobs and sessions that still need the process, whatever the status is. The Runtime keeps the
     * binding until it is 0. Subscriptions and holds do not have to be counted, the Runtime knows them.
     */
    int activeWork;
}
