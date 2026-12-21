package dev.moss.runtime.service

import android.os.IInterface
import android.util.Log
import dev.moss.runtime.contract.Delivery
import dev.moss.runtime.contract.sendOneway
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Repeats oneway calls to the Runtime while its Binder buffer is full. */
internal object Retry {
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "agent-retry").apply { isDaemon = true } }

    fun later(millis: Long, action: () -> Unit) {
        timer.schedule(action, millis, TimeUnit.MILLISECONDS)
    }

    /** [onGone] runs when the receiver no longer exists or did not take the message for seconds. */
    fun send(target: IInterface, what: String, attempt: Int = 1, onGone: () -> Unit = {}, call: () -> Unit) {
        when (sendOneway(target, call)) {
            Delivery.SENT -> Unit
            Delivery.BUSY ->
                if (attempt < MAX_ATTEMPTS) later(DELAY_MILLIS * attempt) { send(target, what, attempt + 1, onGone, call) }
                else {
                    Log.w("AgentService", "$what was not taken by the Runtime")
                    onGone()
                }
            Delivery.GONE -> {
                Log.w("AgentService", "$what was not delivered, the Runtime process ended")
                onGone()
            }
        }
    }

    const val DELAY_MILLIS = 20L
    private const val MAX_ATTEMPTS = 20
}
