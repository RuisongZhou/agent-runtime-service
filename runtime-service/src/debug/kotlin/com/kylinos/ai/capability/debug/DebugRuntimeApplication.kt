package com.kylinos.ai.capability.debug

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import android.util.Log
import com.kylinos.ai.capability.android.RuntimeApplication
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.policy.Pairings
import java.util.concurrent.atomic.AtomicInteger

class DebugRuntimeApplication : RuntimeApplication() {
    val packageEventsToLose = AtomicInteger()

    override fun onPackageChanged(packageName: String) {
        if (packageEventsToLose.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) {
            Log.w("Runtime", "test control: lost the change of $packageName")
        } else {
            super.onPackageChanged(packageName)
        }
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
