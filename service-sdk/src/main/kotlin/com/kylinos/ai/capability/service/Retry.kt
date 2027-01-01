package com.kylinos.ai.capability.service

import android.os.IInterface
import android.util.Log
import com.kylinos.ai.capability.contract.Delivery
import com.kylinos.ai.capability.contract.sendOneway
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Repeats oneway calls to the Runtime while its Binder buffer is full. */
internal object Retry {
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "agent-retry").apply { isDaemon = true } }

    fun later(millis: Long, action: () -> Unit) {
        timer.schedule(action, millis, TimeUnit.MILLISECONDS)
    }

    /**
     * [onGone] runs when the receiver no longer exists or did not take the message for seconds. [onEnd] runs once
     * the message is not needed any more, whatever became of it.
     */
    fun send(target: IInterface, what: String, attempt: Int = 1, onGone: () -> Unit = {}, onEnd: () -> Unit = {}, call: () -> Unit) {
        when (sendOneway(target, call)) {
            Delivery.SENT -> Unit
            Delivery.BUSY ->
                if (attempt < MAX_ATTEMPTS) return later(DELAY_MILLIS * attempt) { send(target, what, attempt + 1, onGone, onEnd, call) }
                else {
                    Log.w("CapabilityService", "$what was not taken by the Runtime")
                    onGone()
                }
            Delivery.GONE -> {
                Log.w("CapabilityService", "$what was not delivered, the Runtime process ended")
                onGone()
            }
        }
        onEnd()
    }

    const val DELAY_MILLIS = 20L
    private const val MAX_ATTEMPTS = 20
}
