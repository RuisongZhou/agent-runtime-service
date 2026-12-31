package com.kylinos.ai.capability

/** Limits and timeouts. The defaults are starting points to be tuned on the target device. */
data class RuntimeConfig(
    val maxInFlight: Int = 256,
    val maxInFlightPerConnection: Int = 32,
    val maxInFlightPerService: Int = 32,
    /** Separate budget so that cancellation and health checks still work when calls are saturated. */
    val maxControlPerConnection: Int = 16,
    val maxConnections: Int = 64,
    /** Requests of one connection that were received but not looked at yet. */
    val maxUnreadPerConnection: Int = 64,
    /** Calls that may wait for one Service to finish binding. */
    val maxBindWaiters: Int = 32,
    val maxCallMillis: Long = 10 * 60_000,

    val bindTimeoutMillis: Long = 5_000,
    val syncCallTimeoutMillis: Long = 2_000,
    val bindBackoffMinMillis: Long = 200,
    val bindBackoffMaxMillis: Long = 10_000,
    /** A Service that was not used for this long is unbound, unless it still has work to do. */
    val idleReleaseMillis: Long = 5 * 60_000,

    val eventWindow: Int = 16,
    val eventBufferPerSubscription: Int = 64,
    val eventBufferBytesPerSubscription: Int = 256 * 1024,
    val maxSubscriptionsPerConnection: Int = 32,
    /** Events of one Service that may wait for processing. Protects against senders that ignore credits. */
    val maxPendingEventsPerService: Int = 128,
    /** Events that arrive before the terminal callback which introduces their subscription. */
    val earlyEventBuffer: Int = 64,
    val earlyEventMillis: Long = 5_000,
    val progressPerSecond: Int = 20,

    val holdCheckAttempts: Int = 5,
    val holdCheckRetryMillis: Long = 500,
    /** How long the process of a Service has to be gone before its holds are released without its answer. */
    val holdReleaseMillis: Long = 30_000,
    /** Delay before checking a hold whose call timed out. */
    val holdCheckAfterTimeoutMillis: Long = 1_000,
    /** Holds without any update for this long are checked again. */
    val holdStaleMillis: Long = 60_000,

    val catalogMaxAgeMillis: Long = 5 * 60_000,
    val catalogRescanMillis: Long = 15 * 60_000,

    /** How long another app may take to say who it is and to receive the answer. */
    val presentMillis: Long = 3_000,
    val handshakeMillis: Long = 10_000,
    val pingMillis: Long = 20_000,
    val silenceMillis: Long = 60_000,
    /**
     * The same for a machine on the network. Its Bridge sends something every 5 seconds. A machine that sleeps
     * does not, and counts as offline until it wakes up and connects again.
     */
    val guestSilenceMillis: Long = 15_000,
    /** How long an agent may take to read the last frames after its connection ended. */
    val farewellMillis: Long = 5_000,
)
