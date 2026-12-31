package com.kylinos.ai.capability.binding

import com.kylinos.ai.capability.RuntimeThreads
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs blocking calls to one Service, or on files of one owner, one at a time.
 *
 * A synchronous Binder call cannot be cancelled, and neither can a system call. When it exceeds its time limit the caller is told,
 * but the lane stays closed until the call really returns, so a stuck Service holds one thread only.
 */
class SyncLane(private val threads: RuntimeThreads, private val timeoutMillis: Long, private val maxWaiting: Int = MAX_WAITING) {
    sealed interface Outcome<out T> {
        data class Done<T>(val value: T) : Outcome<T>
        data class Failed(val reason: String, val cause: Exception? = null) : Outcome<Nothing>
    }

    private class Task(val run: () -> Unit, val reject: (String) -> Unit)

    private val lock = Any()
    private val waiting = ArrayDeque<Task>()
    private var running: Task? = null

    /** Set while a call has exceeded its time limit and has not returned. */
    @Volatile
    var stuck = false
        private set

    fun <T> submit(call: () -> T, callback: (Outcome<T>) -> Unit) {
        val finished = AtomicBoolean()
        fun finish(outcome: Outcome<T>) {
            if (finished.compareAndSet(false, true)) threads.control.execute { callback(outcome) }
        }
        lateinit var task: Task
        task = Task(
            run = {
                val timer = threads.after(timeoutMillis) {
                    if (markStuck(task)) finish(Outcome.Failed("the Service did not answer within $timeoutMillis ms"))
                }
                val outcome = try {
                    Outcome.Done(call())
                } catch (e: Exception) {
                    // Remote exceptions of every kind mean the same here: no usable answer.
                    Outcome.Failed("synchronous call failed: ${e.javaClass.simpleName}", e)
                }
                timer.cancel(false)
                finish(outcome)
            },
            reject = { finish(Outcome.Failed(it)) },
        )
        val rejection = synchronized(lock) {
            when {
                stuck -> "an earlier synchronous call has not returned"
                waiting.size >= maxWaiting -> "too many synchronous calls are waiting"
                else -> {
                    waiting.addLast(task)
                    null
                }
            }
        }
        if (rejection != null) task.reject(rejection) else startNext()
    }

    /** Returns false when the call returned just before its time limit. */
    private fun markStuck(task: Task): Boolean {
        val dropped = synchronized(lock) {
            if (running !== task) return false
            stuck = true
            waiting.toList().also { waiting.clear() }
        }
        dropped.forEach { it.reject("an earlier synchronous call has not returned") }
        return true
    }

    private fun startNext() {
        val task = synchronized(lock) {
            if (running != null) return
            (waiting.removeFirstOrNull() ?: return).also { running = it }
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
            running = null
            stuck = false
        }
        startNext()
    }

    private companion object {
        const val MAX_WAITING = 16
    }
}
