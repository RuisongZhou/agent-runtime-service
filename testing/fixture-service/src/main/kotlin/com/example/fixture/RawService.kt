package com.example.fixture

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.Process
import com.kylinos.ai.capability.contract.DescriptorParser
import com.kylinos.ai.capability.contract.toSpi
import com.kylinos.ai.capability.spi.CancelRequest
import com.kylinos.ai.capability.spi.CancelResult
import com.kylinos.ai.capability.spi.ICapabilityCallback
import com.kylinos.ai.capability.spi.ICapabilityService
import com.kylinos.ai.capability.spi.ICancelCallback
import com.kylinos.ai.capability.spi.IRuntimeControlCallback
import com.kylinos.ai.capability.spi.IRuntimeEventCallback
import com.kylinos.ai.capability.spi.InvokeError
import com.kylinos.ai.capability.spi.InvokeRequest
import com.kylinos.ai.capability.spi.InvokeResult
import com.kylinos.ai.capability.spi.ResourceHold
import com.kylinos.ai.capability.spi.ResourceSnapshot
import com.kylinos.ai.capability.spi.ServiceHealth
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * Implements the interface directly and answers nothing by itself. Tests decide when each callback
 * happens, including ones a well-behaved Service would never send.
 */
class RawService : Service() {
    class Received(val request: InvokeRequest, val callback: ICapabilityCallback)

    override fun onCreate() {
        super.onCreate()
        if (brokenMarker(this).exists()) Process.killProcess(Process.myPid())
    }

    override fun onBind(intent: Intent): IBinder = object : ICapabilityService.Stub() {
        override fun describe() = DescriptorParser { path, _ -> assets.open(path).use { it.readBytes() } }.parse("capability/service.json").toSpi()
        override fun getHealth() = ServiceHealth().also { it.status = "ready" }

        override fun invoke(request: InvokeRequest, callback: ICapabilityCallback) {
            FixtureControl.invocations.incrementAndGet()
            RECEIVED += Received(request, callback)
        }

        override fun cancel(request: CancelRequest, callback: ICancelCallback) =
            callback.onCancelResult(CancelResult().also { it.requestId = request.requestId; it.accepted = true })

        override fun setRuntimeCallbacks(interfaceVersion: Int, control: IRuntimeControlCallback, events: IRuntimeEventCallback) {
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
