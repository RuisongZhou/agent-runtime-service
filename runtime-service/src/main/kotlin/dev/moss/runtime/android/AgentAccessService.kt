package dev.moss.runtime.android

import android.app.Service
import android.content.Intent
import android.os.IBinder
import dev.moss.runtime.R
import dev.moss.runtime.api.IAgentAccess
import dev.moss.runtime.contract.ContractNames
import dev.moss.runtime.policy.AppIdentity
import dev.moss.runtime.policy.Pairings
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Where the user's decisions about agents arrive. Separate from diagnostics, which may only read. */
class AgentAccessService : Service() {
    override fun onBind(intent: Intent): IBinder = object : IAgentAccess.Stub() {
        private val runtime = application as RuntimeApplication

        /** The interface can be passed on to another process, so the bind permission alone is not enough. */
        private fun pairings(): Pairings {
            enforceCallingPermission(ContractNames.PERMISSION_MANAGE_AGENTS, "agent access")
            return runtime.pairings
        }

        private fun installed() = runtime.core.catalog.snapshot.entries

        override fun getSnapshot(): String {
            val state = pairings().snapshot()
            return buildJsonObject {
                put("schemaVersion", ContractNames.AGENT_ACCESS_SCHEMA)
                put("enabled", resources.getBoolean(R.bool.guest_gateway_socket))
                put("supportsTrust", resources.getBoolean(R.bool.guest_gateway_socket))
                put("services", JsonArray(installed().values.sortedBy { it.serviceId }.map { entry ->
                    buildJsonObject {
                        put("id", entry.serviceId)
                        put("name", entry.declaration.name)
                        entry.declaration.description?.let { put("description", it) }
                    }
                }))
                state.forEach { (key, value) -> put(key, value) }
            }.let(JsonObject::toString)
        }

        override fun allow(requestId: String, code: String, serviceIds: Array<String>) =
            pairings().allow(requestId, code, serviceIds.toSet(), installed().keys).wire()

        override fun deny(requestId: String, code: String) = pairings().deny(requestId, code).wire()

        override fun change(agentId: String, serviceIds: Array<String>) =
            pairings().change(agentId, serviceIds.toSet(), installed().keys).wire()

        override fun revoke(agentId: String) = pairings().revoke(agentId).wire()

        override fun restore(revokedId: String) = pairings().restore(revokedId).wire()

        override fun trust(packageName: String, uid: Int, certificate: String, serviceIds: Array<String>): String {
            val policy = pairings()
            if (!resources.getBoolean(R.bool.guest_gateway_socket)) return Pairings.Outcome.GONE.wire()
            return policy.trust(AppIdentity(packageName, certificate), uid, serviceIds.toSet(), installed().keys).wire()
        }

        override fun removeTrust(agentId: String) = pairings().removeTrust(agentId).wire()

        private fun Pairings.Outcome.wire() = name.lowercase()
    }
}
