package dev.moss.runtime.console

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import dev.moss.runtime.api.IAgentAccess
import dev.moss.runtime.contract.ContractNames
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** What the page shows about agents. Without [access], [message] tells why. */
internal data class AccessState(val access: AgentAccess?, val message: String = "")

/** Reads and decides which agents may use which Services. Like the status, it never starts the Runtime. */
internal class AccessConnection(private val context: Context, private val publish: (AccessState) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var connection: ServiceConnection? = null
    private var remote: IAgentAccess? = null
    private var reading = false

    /** Whether a decision could be sent now. */
    val ready get() = remote != null

    /** Called with every status, so both follow the same rhythm. */
    fun follow(availability: Availability) {
        if (availability != Availability.RUNNING) {
            close()
            return publish(AccessState(null, UNAVAILABLE))
        }
        val reader = remote
        if (reader != null) read(reader) else if (connection == null) bind()
    }

    fun close() {
        connection?.let(context::unbindService)
        connection = null
        remote = null
    }

    fun shutdown() = worker.shutdown()

    fun apps(show: (List<AppChoice>) -> Unit) {
        worker.execute {
            val choices = runCatching { installedApps(context.packageManager) }.getOrDefault(emptyList())
            handler.post { show(choices) }
        }
    }

    private fun bind() {
        if (context.checkSelfPermission(ContractNames.PERMISSION_MANAGE_AGENTS) != PackageManager.PERMISSION_GRANTED) {
            return publish(AccessState(null, "缺少接入管理权限，或当前 Runtime 版本不支持接入管理。"))
        }
        val candidate = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (connection !== this) return
                remote = IAgentAccess.Stub.asInterface(binder).also(::read)
            }

            override fun onServiceDisconnected(name: ComponentName) {
                if (connection === this) remote = null
            }

            override fun onBindingDied(name: ComponentName) {
                if (connection === this) close()
            }
        }
        connection = candidate
        val intent = Intent().setClassName(ContractNames.RUNTIME_PACKAGE, ContractNames.AGENT_ACCESS_COMPONENT)
        val bound = try {
            context.bindService(intent, candidate, Context.BIND_WAIVE_PRIORITY or Context.BIND_NOT_FOREGROUND)
        } catch (_: SecurityException) {
            false
        }
        if (!bound) {
            close()
            publish(AccessState(null, UNAVAILABLE))
        }
    }

    private fun read(reader: IAgentAccess) {
        if (reading) return
        reading = true
        worker.execute {
            val access = try {
                parseAccess(reader.snapshot)?.let { state ->
                    val packages = (state.paired.values + state.trusted.values).map { it.packageName }.distinct()
                        .associateWith { installedApp(context.packageManager, it) }
                    val unverified = (state.paired + state.trusted).filter { (id, app) ->
                        val current = packages[app.packageName]
                        current?.certificate != app.certificate || (id in state.paired && current.uid != app.uid)
                    }.keys
                    state.copy(unverified = unverified)
                }
            } catch (_: RemoteException) {
                null
            } catch (_: RuntimeException) {
                null
            }
            handler.post {
                reading = false
                if (remote === reader) publish(access?.let { AccessState(it) } ?: AccessState(null, UNAVAILABLE))
            }
        }
    }

    /**
     * [done] gets the answer of the Runtime, or `lost` when nobody knows whether it was carried out. It is
     * also told after this window is gone.
     */
    fun decide(action: (IAgentAccess) -> String, done: (String) -> Unit) {
        val target = remote ?: return done(OpenDecision.LOST)
        try {
            worker.execute {
                val outcome = try {
                    action(target)
                } catch (_: RemoteException) {
                    OpenDecision.LOST
                } catch (_: RuntimeException) {
                    OpenDecision.LOST
                }
                handler.post {
                    done(outcome)
                    if (remote === target) read(target)
                }
            }
        } catch (_: RejectedExecutionException) {
            done(OpenDecision.LOST)
        }
    }

    private companion object {
        const val UNAVAILABLE = "接入管理暂不可用"
    }
}
