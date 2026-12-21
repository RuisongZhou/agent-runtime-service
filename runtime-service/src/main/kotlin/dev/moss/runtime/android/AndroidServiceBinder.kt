package dev.moss.runtime.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import dev.moss.runtime.binding.ServiceBinder
import dev.moss.runtime.catalog.CatalogEntry
import dev.moss.runtime.contract.ContractNames
import dev.moss.runtime.spi.IAgentService
import java.util.concurrent.Executor

/** Binds the exact validated component. The executor only receives short connection callbacks. */
class AndroidServiceBinder(private val context: Context, private val executor: Executor) : ServiceBinder {
    override fun bind(entry: CatalogEntry, listener: ServiceBinder.Listener): AutoCloseable? {
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) =
                listener.onConnected(IAgentService.Stub.asInterface(binder))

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
