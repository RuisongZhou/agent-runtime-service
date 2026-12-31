package com.kylinos.ai.capability.debug

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import android.util.Log
import com.kylinos.ai.capability.RuntimeConfig
import com.kylinos.ai.capability.android.RuntimeApplication
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.policy.Pairings
import java.util.concurrent.atomic.AtomicInteger

class DebugRuntimeApplication : RuntimeApplication() {
    val packageEventsToLose = AtomicInteger()

    /**
     * Tests cannot wait for minutes. A property, because it outlives the data of the Runtime that they clear:
     * `adb shell setprop debug.capability.idle_millis 2000`, then restart the Runtime. 0 stands for the default.
     */
    override fun config(): RuntimeConfig {
        val value = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, IDLE_MILLIS) as String
        return value.toLongOrNull()?.takeIf { it > 0 }?.let { super.config().copy(idleReleaseMillis = it) } ?: super.config()
    }

    override fun onPackageChanged(packageName: String) {
        if (packageEventsToLose.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) {
            Log.w("Runtime", "test control: lost the change of $packageName")
        } else {
            super.onPackageChanged(packageName)
        }
    }

    private companion object {
        const val IDLE_MILLIS = "debug.capability.idle_millis"
    }
}

class TestControlProvider : ContentProvider() {
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val app = context!!.applicationContext as DebugRuntimeApplication
        when (method) {
            "forgetRevoked" -> {
                app.enforceCallingPermission(ContractNames.PERMISSION_MANAGE_AGENTS, "agent access")
                check(app.pairings.forgetRevoked(arg!!) == Pairings.Outcome.DONE)
            }
            "losePackageEvents" -> app.packageEventsToLose.set(arg!!.toInt())
            else -> throw IllegalArgumentException("unknown method $method")
        }
        return Bundle.EMPTY
    }

    override fun onCreate() = true
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
