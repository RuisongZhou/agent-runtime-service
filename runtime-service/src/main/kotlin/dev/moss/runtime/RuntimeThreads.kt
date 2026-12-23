package dev.moss.runtime

import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Bounded pools, split so that cancellations and releases never wait behind calls or events. */
class RuntimeThreads(private val onUncaught: (Throwable) -> Unit) : AutoCloseable {
    /** Parses and dispatches requests, one lane per connection. */
    val calls: ExecutorService = pool("calls", threads = 8, queue = 128)

    /** Terminal callbacks, releases and cancellations. Its load is bounded by the calls in flight. */
    val control: ExecutorService = pool("control", threads = 4, queue = Int.MAX_VALUE)

    /** Business events. Load is bounded per Service before submission. */
    val events: ExecutorService = pool("events", threads = 2, queue = Int.MAX_VALUE)

    /** One thread, so a refresh and everything queued after it stay in order. */
    val catalog: ExecutorService = pool("catalog", threads = 1, queue = Int.MAX_VALUE)

    /** Blocking Binder calls. Each Service occupies at most one of these threads. */
    val blocking: ExecutorService =
        ThreadPoolExecutor(0, 32, 30, TimeUnit.SECONDS, SynchronousQueue(), factory("blocking"))

    /** A cancelled task is dropped at once, because it can hold on to a whole connection. */
    private val timers: ScheduledExecutorService =
        ScheduledThreadPoolExecutor(1, factory("timers")).apply { removeOnCancelPolicy = true }

    /** Runs tasks one after another on [pool], for work whose order matters. */
    fun serial(pool: Executor): Executor {
        val waiting = ArrayDeque<Runnable>()
        var running = false
        fun drain() {
            while (true) {
                val task = synchronized(waiting) { waiting.removeFirstOrNull() ?: run { running = false; return } }
                guarded(task::run).run()
            }
        }
        return Executor { task ->
            val start = synchronized(waiting) {
                waiting.addLast(task)
                !running.also { running = true }
            }
            if (!start) return@Executor
            try {
                pool.execute(::drain)
            } catch (e: RejectedExecutionException) {
                synchronized(waiting) {
                    running = false
                    waiting.clear()
                }
                throw e
            }
        }
    }

    /** Runs [action] on [executor] after the delay. The timer thread itself never does work. */
    fun after(millis: Long, executor: Executor = control, action: () -> Unit): ScheduledFuture<*> =
        timers.schedule({ executor.execute(guarded(action)) }, millis, TimeUnit.MILLISECONDS)

    fun every(millis: Long, executor: Executor = control, action: () -> Unit): ScheduledFuture<*> =
        timers.scheduleWithFixedDelay({ executor.execute(guarded(action)) }, millis, millis, TimeUnit.MILLISECONDS)

    private fun guarded(action: () -> Unit) = Runnable {
        try {
            action()
        } catch (e: Exception) {
            onUncaught(e)
        }
    }

    private fun pool(name: String, threads: Int, queue: Int): ExecutorService {
        val executor = object : ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, LinkedBlockingQueue(queue), factory(name)) {
            override fun afterExecute(r: Runnable, t: Throwable?) {
                if (t != null) onUncaught(t)
            }
        }
        executor.allowCoreThreadTimeOut(true)
        return executor
    }

    private fun factory(name: String): ThreadFactory {
        val counter = AtomicInteger()
        return ThreadFactory { task ->
            Thread(task, "runtime-$name-${counter.incrementAndGet()}").apply {
                isDaemon = true
                // A defect in one request must not take down the platform for everyone else.
                setUncaughtExceptionHandler { _, e -> onUncaught(e) }
            }
        }
    }

    override fun close() {
        listOf(calls, control, events, catalog, blocking, timers).forEach { it.shutdownNow() }
    }
}
