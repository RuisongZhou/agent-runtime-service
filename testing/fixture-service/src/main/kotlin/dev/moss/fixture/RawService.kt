package dev.moss.fixture

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.Process
import dev.moss.runtime.contract.DescriptorParser
import dev.moss.runtime.contract.toSpi
import dev.moss.runtime.spi.CancelRequest
import dev.moss.runtime.spi.CancelResult
import dev.moss.runtime.spi.IAgentCallback
import dev.moss.runtime.spi.IAgentService
import dev.moss.runtime.spi.ICancelCallback
import dev.moss.runtime.spi.IRuntimeControlCallback
import dev.moss.runtime.spi.IRuntimeEventCallback
import dev.moss.runtime.spi.InvokeError
import dev.moss.runtime.spi.InvokeRequest
import dev.moss.runtime.spi.InvokeResult
import dev.moss.runtime.spi.ResourceHold
import dev.moss.runtime.spi.ResourceSnapshot
import dev.moss.runtime.spi.ServiceHealth
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * Implements the interface directly and answers nothing by itself. Tests decide when each callback
 * happens, including ones a well-behaved Service would never send.
 */
class RawService : Service() {
    class Received(val request: InvokeRequest, val callback: IAgentCallback)

    override fun onCreate() {
        super.onCreate()
        if (brokenMarker(this).exists()) Process.killProcess(Process.myPid())
    }

    override fun onBind(intent: Intent): IBinder = object : IAgentService.Stub() {
        override fun describe() = DescriptorParser { path, _ -> assets.open(path).use { it.readBytes() } }.parse("agent/service.json").toSpi()
        override fun getHealth() = ServiceHealth().also { it.status = "ready" }

        override fun invoke(request: InvokeRequest, callback: IAgentCallback) {
            FixtureControl.invocations.incrementAndGet()
            RECEIVED += Received(request, callback)
        }

        override fun cancel(request: CancelRequest, callback: ICancelCallback) =
            callback.onCancelResult(CancelResult().also { it.requestId = request.requestId; it.accepted = true })

        override fun setRuntimeCallbacks(control: IRuntimeControlCallback, events: IRuntimeEventCallback) {
            controls += control
        }

        override fun getResourceHolds(): ResourceSnapshot {
            snapshotGate?.await()
            return ResourceSnapshot().also { it.ready = ready; it.holds = snapshot }
        }
    }

    companion object {
        /** While this file exists, the process ends whenever the Service is started. */
        fun brokenMarker(context: Context) = File(context.filesDir, "broken")

        val RECEIVED = CopyOnWriteArrayList<Received>()

        /** One per binding. The last one is current. */
        val controls = CopyOnWriteArrayList<IRuntimeControlCallback>()

        @Volatile var ready = true
        @Volatile var snapshot: Array<ResourceHold> = emptyArray()

        /** While set, getResourceHolds blocks, as if the process hung. */
        @Volatile var snapshotGate: CountDownLatch? = null

        fun complete(index: Int, holdState: String?) = RECEIVED[index].let { received ->
            received.callback.onComplete(InvokeResult().also {
                it.invocationId = received.request.invocationId
                it.status = "ok"
                it.holdState = holdState
            })
        }

        fun fail(index: Int, holdState: String?) = RECEIVED[index].let { received ->
            received.callback.onError(InvokeError().also {
                it.invocationId = received.request.invocationId
                it.code = "RAW_FAILED"
                it.holdState = holdState
            })
        }
    }
}
