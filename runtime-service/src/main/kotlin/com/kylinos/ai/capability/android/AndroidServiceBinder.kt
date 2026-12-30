package com.kylinos.ai.capability.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import com.kylinos.ai.capability.binding.ServiceBinder
import com.kylinos.ai.capability.binding.ServiceProcess
import com.kylinos.ai.capability.catalog.CatalogEntry
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.spi.ICapabilityService
import java.util.concurrent.Executor

/** Binds the exact validated component. The executor only receives short connection callbacks. */
class AndroidServiceBinder(private val context: Context, private val executor: Executor) : ServiceBinder {
    /** Keeps the Binder object, because death is only reported for objects still referenced. */
    private class BinderProcess(private val binder: IBinder, private val listener: ServiceBinder.Listener) : ServiceProcess, IBinder.DeathRecipient {
        @Volatile
        override var alive = true
            private set

        init {
            try {
                binder.linkToDeath(this, 0)
            } catch (e: RemoteException) {
                alive = false
            }
        }

        override fun binderDied() {
            alive = false
            listener.onProcessEnded()
        }

        override fun forget() {
            if (!alive) return
            try {
                binder.unlinkToDeath(this, 0)
            } catch (e: NoSuchElementException) {
                // It ended in this moment.
            }
        }
    }

    override fun bind(entry: CatalogEntry, listener: ServiceBinder.Listener): AutoCloseable? {
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) =
                listener.onConnected(ICapabilityService.Stub.asInterface(binder), BinderProcess(binder, listener))

            override fun onServiceDisconnected(name: ComponentName) = listener.onLost("the Service process ended")
            override fun onBindingDied(name: ComponentName) = listener.onLost("the component was replaced")
            override fun onNullBinding(name: ComponentName) = listener.onLost("the component returned no interface")
        }
        val intent = Intent(ContractNames.ACTION_CAPABILITY_SERVICE)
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
