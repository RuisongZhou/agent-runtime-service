package dev.moss.runtime.android

import android.app.Service
import android.content.Intent
import android.os.IBinder
import dev.moss.runtime.api.IRuntimeDiagnostics
import dev.moss.runtime.contract.ContractNames

class RuntimeDiagnosticsService : Service() {
    override fun onBind(intent: Intent): IBinder = object : IRuntimeDiagnostics.Stub() {
        override fun getSnapshot(schemaVersion: Int): String? {
            enforceCallingPermission(ContractNames.PERMISSION_DIAGNOSTICS, "Runtime diagnostics")
            if (schemaVersion != ContractNames.DIAGNOSTICS_SCHEMA) return null
            val runtime = application as RuntimeApplication
            return runtime.core.diagnostics(runtime.guests.connectedGuests(), runtime.foreground)
        }
    }
}
