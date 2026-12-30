package com.kylinos.ai.capability.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter

/** Reports packages that were installed, replaced, removed, enabled or disabled. */
class PackageMonitor(private val onChange: (packageName: String) -> Unit) : BroadcastReceiver() {
    fun register(context: Context) {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        // Only the system can send these broadcasts.
        context.registerReceiver(this, filter, Context.RECEIVER_NOT_EXPORTED)
    }

    override fun onReceive(context: Context, intent: Intent) {
        intent.data?.schemeSpecificPart?.let(onChange)
    }
}
