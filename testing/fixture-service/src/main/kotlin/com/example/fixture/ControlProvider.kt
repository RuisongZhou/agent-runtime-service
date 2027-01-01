package com.example.fixture

import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import com.kylinos.ai.capability.api.IAgentAccess
import com.kylinos.ai.capability.api.IRuntimeDiagnostics
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.HealthStatus
import com.kylinos.ai.capability.contract.wireValueOrNull
import com.kylinos.ai.capability.spi.ResourceHold
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** Switches shared by the fixture Services of one process. */
object FixtureControl {
    val invocations = AtomicInteger()

    /** Old jobs that tried to go on after their hold had ended. */
    val fenced = AtomicInteger()

    @Volatile var health = HealthStatus.READY
    @Volatile var busy = false
    @Volatile var lastStreamEnd: String? = null

    @Volatile private var pause: CountDownLatch? = null

    fun waitWhilePaused() {
        pause?.await()
    }

    fun setPaused(paused: Boolean) {
        pause?.countDown()
        pause = if (paused) CountDownLatch(1) else null
    }
}

class ControlProvider : ContentProvider() {
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val result = Bundle()
        when (method) {
            "readDiagnostics" -> {
                val remote = IRuntimeDiagnostics.Stub.asInterface(extras!!.getBinder("remote"))
                val attempts = listOf({ remote.getSnapshot(ContractNames.DIAGNOSTICS_SCHEMA) }, { remote.getLog(0) })
                result.putBoolean("denied", attempts.all { attempt ->
                    try {
                        attempt()
                        false
                    } catch (_: SecurityException) {
                        true
                    }
                })
            }
            "readAgentAccess" -> {
                val remote = IAgentAccess.Stub.asInterface(extras!!.getBinder("remote"))
                val attempts = listOf(
                    { remote.snapshot }, { remote.revoke(arg) }, { remote.restore(arg) }, { remote.allow(arg, "", arrayOf("memory")) },
                    { remote.trust("example.agent", 10123, "0".repeat(64), arrayOf("memory")) }, { remote.removeTrust(arg) },
                    { remote.snapshotPart("stale", 0) },
                    { remote.decideService("stale", "allow", "example.service", 10123, "0".repeat(64), emptyArray()) },
                    { remote.editAgent("stale", "change", arg, "", -1, "", arrayOf("fixture.alpha")) },
                )
                result.putBoolean("denied", attempts.all { attempt ->
                    try {
                        attempt()
                        false
                    } catch (_: SecurityException) {
                        true
                    }
                })
            }
            "bindAgentAccess" -> {
                val connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName, service: IBinder) = Unit
                    override fun onServiceDisconnected(name: ComponentName) = Unit
                }
                val intent = Intent().setClassName(ContractNames.RUNTIME_PACKAGE, ContractNames.AGENT_ACCESS_COMPONENT)
                result.putString("outcome", try {
                    if (context!!.bindService(intent, connection, Context.BIND_AUTO_CREATE)) "bound" else "not found"
                } catch (_: SecurityException) {
                    "denied"
                } finally {
                    // Also after a refusal, or the system keeps the record.
                    runCatching { context!!.unbindService(connection) }
                })
            }
            "stats" -> {
                result.putInt("pid", Process.myPid())
                result.putInt("invocations", FixtureControl.invocations.get())
                result.putInt("fenced", FixtureControl.fenced.get())
                result.putInt("jobs", JobStore.of(context!!).countJobs())
                result.putString("lastStreamEnd", FixtureControl.lastStreamEnd)
                result.putStringArrayList("actions", ArrayList(FixtureService.ACTIONS.toList()))
            }
            "health" -> FixtureControl.health = wireValueOrNull<HealthStatus>(arg)!!
            "busy" -> FixtureControl.busy = arg.toBoolean()
            "pause" -> FixtureControl.setPaused(arg.toBoolean())
            "crash" -> Process.killProcess(Process.myPid())
            "raw.received" -> result.putStringArrayList("holds", ArrayList(RawService.RECEIVED.map { it.request.holdId.orEmpty() }))
            "raw.complete" -> RawService.complete(context!!, arg!!.toInt(), extras?.getString("hold"), extras?.getString("file"))
            "raw.fail" -> RawService.fail(arg!!.toInt(), extras?.getString("hold"))
            // Optionally through the callback of an earlier binding.
            "raw.release" -> RawService.controls.let { it[extras?.getInt("binding", it.size - 1) ?: (it.size - 1)] }.onResourceReleased(arg)
            "raw.block" -> {
                RawService.snapshotGate?.countDown()
                RawService.snapshotGate = if (arg.toBoolean()) CountDownLatch(1) else null
            }
            "raw.broken" -> RawService.brokenMarker(context!!).run { if (arg.toBoolean()) createNewFile() else delete() }
            "raw.ready" -> RawService.ready = arg.toBoolean()
            "raw.snapshot" -> RawService.snapshot = arg!!.split(',').filter { it.isNotEmpty() }.map { index ->
                val request = RawService.RECEIVED[index.toInt()].request
                ResourceHold().also {
                    it.resourceId = "system.ui"
                    it.holdId = request.holdId
                    it.callerId = request.callerId
                    it.sessionId = request.sessionId
                    it.holdState = "active"
                }
            }.toTypedArray()
            else -> throw IllegalArgumentException("unknown method $method")
        }
        return result
    }

    override fun onCreate() = true
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
