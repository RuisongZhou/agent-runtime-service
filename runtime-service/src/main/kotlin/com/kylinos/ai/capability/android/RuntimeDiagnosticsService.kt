package com.kylinos.ai.capability.android

import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.kylinos.ai.capability.api.IRuntimeDiagnostics
import com.kylinos.ai.capability.contract.ContractNames

class RuntimeDiagnosticsService : Service() {
    override fun onBind(intent: Intent): IBinder = object : IRuntimeDiagnostics.Stub() {
        override fun getSnapshot(schemaVersion: Int): String? {
            enforceCallingPermission(ContractNames.PERMISSION_DIAGNOSTICS, "Runtime diagnostics")
            if (schemaVersion != ContractNames.DIAGNOSTICS_SCHEMA) return null
            val runtime = application as RuntimeApplication
            return runtime.core.diagnostics(runtime.guests.connectedGuests(), runtime.foreground)
        }

        override fun getLog(after: Long): String {
            enforceCallingPermission(ContractNames.PERMISSION_DIAGNOSTICS, "Runtime diagnostics")
            return (application as RuntimeApplication).core.diagnosticLog(after)
        }
    }
}
