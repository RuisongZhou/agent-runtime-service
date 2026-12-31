package com.kylinos.ai.capability.console

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import com.kylinos.ai.capability.api.IRuntimeDiagnostics
import com.kylinos.ai.capability.contract.ContractNames
import java.util.concurrent.Executors
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal enum class Availability(val title: String, val detail: String) {
    CONNECTING("正在连接 Runtime", "正在读取诊断状态。"),
    NOT_INSTALLED("未安装 Runtime", "安装 Runtime 后，状态页会自动连接。"),
    NOT_RUNNING("Runtime 未运行", "Runtime 运行后，状态页会自动连接。"),
    DISCONNECTED("Runtime 已断开", "Runtime 退出或正在更新。恢复运行后会自动重连。"),
    INCOMPATIBLE("诊断接口版本不兼容", "当前 Runtime 无法提供状态页支持的诊断版本。"),
    DENIED("缺少诊断权限", "状态页需要 DIAGNOSTICS 权限。请检查 APK 签名或系统授权。"),
    RUNNING("运行中", ""),
}

internal data class ConsoleState(
    val availability: Availability,
    val installedVersion: String? = null,
    val snapshot: JsonObject? = null,
)

internal fun parseSnapshot(text: String?): JsonObject? {
    if (text == null) return null
    val snapshot = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
    val version = (snapshot["schemaVersion"] as? JsonPrimitive)?.intOrNull
    return snapshot.takeIf { version == ContractNames.DIAGNOSTICS_SCHEMA && !it.value("instanceId").isNullOrBlank() }
}

/** Reads the state and, into [log], what was logged since the last time. */
internal class StatusConnection(private val context: Context, private val log: LogBuffer, private val publish: (ConsoleState) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val component = ComponentName(ContractNames.RUNTIME_PACKAGE, ContractNames.DIAGNOSTICS_COMPONENT)
    private var active = false
    private var observedRunning = false
    private var disconnectedAt = 0L
    private var boundAt = 0L
    private var connection: ServiceConnection? = null
    private var remote: IRuntimeDiagnostics? = null
    private var reading = false
    private var last = ConsoleState(Availability.CONNECTING)

    /** Whether the user watches something that goes on by itself. */
    var quick = false
        set(value) {
            if (value && !field && active) handler.removeCallbacks(periodic).also { handler.post(periodic) }
            field = value
        }
    private val periodic = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, if (quick) QUICK_POLL_MILLIS else POLL_MILLIS)
        }
    }
    private val packages = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.data?.schemeSpecificPart != ContractNames.RUNTIME_PACKAGE) return
            disconnect()
            refresh()
        }
    }

    fun start() {
        active = true
        context.registerReceiver(packages, IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }, Context.RECEIVER_NOT_EXPORTED)
        handler.post(periodic)
    }

    fun stop() {
        active = false
        // The connection ends here on purpose. Coming back is not a reconnection.
        observedRunning = false
        handler.removeCallbacks(periodic)
        context.unregisterReceiver(packages)
        disconnect()
    }

    fun close() = worker.shutdownNow()

    private fun disconnect() {
        val previous = connection
        connection = null
        remote = null
        if (previous != null) context.unbindService(previous)
    }

    private fun update(state: ConsoleState) {
        val instance = state.snapshot?.get("instanceId")
        if (last.availability != state.availability || instance != last.snapshot?.get("instanceId")) {
            Log.i("RuntimeConsole", "state=${state.availability} instance=$instance version=${state.installedVersion}")
        }
        last = state
        publish(state)
    }

    private fun refresh() {
        if (!active) return
        val manager = context.packageManager
        val info = try {
            manager.getPackageInfo(component.packageName, PackageManager.PackageInfoFlags.of(0))
        } catch (_: PackageManager.NameNotFoundException) {
            observedRunning = false
            disconnect()
            update(ConsoleState(Availability.NOT_INSTALLED))
            return
        }
        val version = "${info.versionName ?: "—"} (${info.longVersionCode})"
        try {
            manager.getServiceInfo(component, PackageManager.ComponentInfoFlags.of(0))
        } catch (_: PackageManager.NameNotFoundException) {
            disconnect()
            update(ConsoleState(Availability.INCOMPATIBLE, version))
            return
        }
        if (context.checkSelfPermission(ContractNames.PERMISSION_DIAGNOSTICS) != PackageManager.PERMISSION_GRANTED) {
            disconnect()
            update(ConsoleState(Availability.DENIED, version))
            return
        }
        val stopped = (info.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_STOPPED != 0
        if (stopped) disconnect()
        val reader = remote
        if (reader != null) {
            if (!reading) read(reader, version)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (observedRunning) {
            disconnectedAt = now
            observedRunning = false
        }
        if (disconnectedAt != 0L && now - disconnectedAt < REBIND_MILLIS) {
            update(ConsoleState(Availability.DISCONNECTED, version))
        } else if (stopped || connection != null || last.availability == Availability.NOT_RUNNING) {
            update(ConsoleState(Availability.NOT_RUNNING, version))
        } else {
            update(ConsoleState(Availability.CONNECTING, version))
        }
        if (stopped) return
        if (connection != null && now - boundAt >= REBIND_MILLIS) disconnect()
        if (connection == null) bind(version)
    }

    private fun bind(version: String) {
        val candidate = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (connection !== this) return
                remote = IRuntimeDiagnostics.Stub.asInterface(binder)
                refresh()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                if (connection !== this) return
                remote = null
                refresh()
            }

            override fun onBindingDied(name: ComponentName) {
                if (connection !== this) return
                disconnect()
                refresh()
            }

            override fun onNullBinding(name: ComponentName) {
                if (connection !== this) return
                disconnect()
                update(ConsoleState(Availability.INCOMPATIBLE, version))
            }
        }
        connection = candidate
        boundAt = SystemClock.elapsedRealtime()
        try {
            if (!context.bindService(Intent().setComponent(component), candidate, Context.BIND_WAIVE_PRIORITY or Context.BIND_NOT_FOREGROUND)) {
                disconnect()
            }
        } catch (_: SecurityException) {
            connection = null
            update(ConsoleState(Availability.DENIED, version))
        }
    }

    private fun read(reader: IRuntimeDiagnostics, version: String) {
        reading = true
        val position = log.position
        worker.execute {
            var logged: List<LogChunk>? = emptyList()
            val state = try {
                val snapshot = parseSnapshot(reader.getSnapshot(ContractNames.DIAGNOSTICS_SCHEMA))
                if (snapshot == null) ConsoleState(Availability.INCOMPATIBLE, version) else {
                    logged = readLog(position, reader::getLog)
                    ConsoleState(Availability.RUNNING, version, snapshot)
                }
            } catch (_: SecurityException) {
                ConsoleState(Availability.DENIED, version)
            } catch (_: RemoteException) {
                ConsoleState(Availability.DISCONNECTED, version)
            } catch (_: RuntimeException) {
                ConsoleState(Availability.INCOMPATIBLE, version)
            }
            handler.post {
                reading = false
                if (!active || remote !== reader) return@post
                if (state.availability == Availability.RUNNING) {
                    observedRunning = true
                    log.add(logged)
                }
                if (state.availability == Availability.DISCONNECTED) disconnect()
                update(state)
            }
        }
    }

    private companion object {
        const val POLL_MILLIS = 1_000L
        const val QUICK_POLL_MILLIS = 400L
        const val REBIND_MILLIS = 3_000L
    }
}
