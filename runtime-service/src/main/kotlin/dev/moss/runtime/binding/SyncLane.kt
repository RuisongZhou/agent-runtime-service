package dev.moss.runtime.binding

import dev.moss.runtime.RuntimeThreads
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs blocking Binder calls to one Service, one at a time.
 *
 * A synchronous Binder call cannot be cancelled. When it exceeds its time limit the caller is told,
 * but the lane stays closed until the call really returns, so a stuck Service holds one thread only.
 */
class SyncLane(private val threads: RuntimeThreads, private val timeoutMillis: Long) {
    sealed interface Outcome<out T> {
        data class Done<T>(val value: T) : Outcome<T>
        data class Failed(val reason: String) : Outcome<Nothing>
    }

    private class Task(val run: () -> Unit, val reject: (String) -> Unit)

    private val lock = Any()
    private val waiting = ArrayDeque<Task>()
    private var running = false

    /** Set while a call has exceeded its time limit and has not returned. */
    @Volatile
    var stuck = false
        private set

    fun <T> submit(call: () -> T, callback: (Outcome<T>) -> Unit) {
        val finished = AtomicBoolean()
        fun finish(outcome: Outcome<T>) {
            if (finished.compareAndSet(false, true)) threads.control.execute { callback(outcome) }
        }
        val task = Task(
            run = {
                val timer = threads.after(timeoutMillis) {
                    if (!finished.get()) {
                        markStuck()
                        finish(Outcome.Failed("the Service did not answer within $timeoutMillis ms"))
                    }
                }
                val outcome = try {
                    Outcome.Done(call())
                } catch (e: Exception) {
                    // Remote exceptions of every kind mean the same here: no usable answer.
                    Outcome.Failed("synchronous call failed: ${e.javaClass.simpleName}")
                }
                timer.cancel(false)
                finish(outcome)
            },
            reject = { finish(Outcome.Failed(it)) },
        )
        val rejection = synchronized(lock) {
            when {
                stuck -> "an earlier synchronous call has not returned"
                waiting.size >= MAX_WAITING -> "too many synchronous calls are waiting"
                else -> {
                    waiting.addLast(task)
                    null
                }
            }
        }
        if (rejection != null) task.reject(rejection) else startNext()
    }

    private fun markStuck() {
        val dropped = synchronized(lock) {
            stuck = true
            waiting.toList().also { waiting.clear() }
        }
        dropped.forEach { it.reject("an earlier synchronous call has not returned") }
    }

    private fun startNext() {
        val task = synchronized(lock) {
            if (running) return
            val next = waiting.removeFirstOrNull() ?: return
            running = true
            next
        }
        try {
            threads.blocking.execute {
                try {
                    task.run()
                } finally {
                    finishRunning()
                }
            }
        } catch (e: RejectedExecutionException) {
            task.reject("no thread is available for synchronous calls")
            finishRunning()
        }
    }

    private fun finishRunning() {
        synchronized(lock) {
            running = false
            stuck = false
        }
        startNext()
    }

    private companion object {
        const val MAX_WAITING = 16
    }
}
