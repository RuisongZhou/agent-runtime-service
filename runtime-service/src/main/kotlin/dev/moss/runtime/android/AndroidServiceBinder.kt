package dev.moss.runtime.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import dev.moss.runtime.binding.ServiceBinder
import dev.moss.runtime.binding.ServiceProcess
import dev.moss.runtime.catalog.CatalogEntry
import dev.moss.runtime.contract.ContractNames
import dev.moss.runtime.spi.IAgentService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/** Binds the exact validated component. The executor only receives short connection callbacks. */
class AndroidServiceBinder(private val context: Context, private val executor: Executor) : ServiceBinder {
    /** Living processes. Keeps their Binder objects, because death is only reported for objects still referenced. */
    private val processes = ConcurrentHashMap<IBinder, BinderProcess>()

    private inner class BinderProcess(private val binder: IBinder) : ServiceProcess, IBinder.DeathRecipient {
        @Volatile
        override var alive = true
            private set

        fun watch() = try {
            binder.linkToDeath(this, 0)
        } catch (e: RemoteException) {
            binderDied()
        }

        override fun binderDied() {
            alive = false
            processes.remove(binder)
        }
    }

    private fun processOf(binder: IBinder): ServiceProcess {
        processes[binder]?.let { return it }
        val created = BinderProcess(binder)
        return processes.putIfAbsent(binder, created) ?: created.also { it.watch() }
    }

    override fun bind(entry: CatalogEntry, listener: ServiceBinder.Listener): AutoCloseable? {
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) =
                listener.onConnected(IAgentService.Stub.asInterface(binder), processOf(binder))

            override fun onServiceDisconnected(name: ComponentName) = listener.onLost("the Service process ended")
            override fun onBindingDied(name: ComponentName) = listener.onLost("the component was replaced")
            override fun onNullBinding(name: ComponentName) = listener.onLost("the component returned no interface")
        }
        val intent = Intent(ContractNames.ACTION_AGENT_SERVICE)
            .setComponent(ComponentName(entry.identity.packageName, entry.identity.className))
        val accepted = try {
            context.bindService(intent, Context.BindServiceFlags.of(Context.BIND_AUTO_CREATE.toLong()), executor, connection)
        } catch (e: SecurityException) {
            false
        }
        if (!accepted) {
            // The platform keeps the connection registered even when it refuses.
            context.unbindService(connection)
            return null
        }
        return AutoCloseable { context.unbindService(connection) }
    }
}
