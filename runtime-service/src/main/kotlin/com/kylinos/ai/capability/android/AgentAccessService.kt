package com.kylinos.ai.capability.android

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.kylinos.ai.capability.R
import com.kylinos.ai.capability.api.IAgentAccess
import com.kylinos.ai.capability.catalog.Catalog
import com.kylinos.ai.capability.catalog.ServiceApprovals
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.policy.AppIdentity
import com.kylinos.ai.capability.policy.Pairings
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class AgentAccessService : Service() {
    private val parts = SnapshotParts(SystemClock::elapsedRealtime, Handler(Looper.getMainLooper())::postDelayed)

    override fun onBind(intent: Intent): IBinder = object : IAgentAccess.Stub() {
        private val runtime = application as RuntimeApplication

        /** Agents use the socket, virtual machines the network and apps Binder. The records are the same. */
        private val acceptsAgents get() = resources.getBoolean(R.bool.guest_gateway_socket)
        private val acceptsGuests get() = runtime.guestAddress() != null
        private val acceptsAnybody get() = acceptsAgents || acceptsGuests || resources.getBoolean(R.bool.app_access)

        private fun manage(action: Catalog.(Pairings) -> String): String {
            enforceCallingPermission(ContractNames.PERMISSION_MANAGE_AGENTS, "agent access")
            return runtime.core.catalog.manage { action(runtime.pairings) }
        }

        private fun readSnapshot(action: Catalog.(Pairings) -> String): String = try {
            manage(action)
        } catch (denied: SecurityException) {
            throw denied
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            ""
        } catch (_: Exception) {
            ""
        }

        override fun getSnapshot() = readSnapshot { policy ->
            val state = policy.snapshot()
            val text = buildJsonObject {
                put("schemaVersion", ContractNames.AGENT_ACCESS_SCHEMA)
                put("enabled", acceptsAnybody)
                put("supportsTrust", acceptsAnybody)
                // Other builds cannot see an app that has not connected yet, so there is nothing to choose from.
                put("supportsPicker", acceptsAgents)
                approvals.describe(this)
                put("services", JsonArray(snapshot.entries.values.map { entry ->
                    buildJsonObject {
                        put("id", entry.serviceId)
                        put("packageName", entry.identity.packageName)
                        put("certificate", entry.identity.signerDigest)
                        put("name", entry.declaration.name.take(96))
                        entry.declaration.description?.let { put("description", it.take(320)) }
                    }
                }))
                state.forEach { (key, value) -> put(key, value) }
            }.let(JsonObject::toString)
            parts.start(text)
        }

        override fun snapshotPart(token: String?, offset: Int) = readSnapshot { parts.read(token, offset) }

        override fun decideService(revision: String, action: String, packageName: String, uid: Int, certificate: String, agentIds: Array<String>) =
            manage { policy ->
                decide(revision, ServiceApprovals.Decision(action, AppIdentity(packageName, certificate), uid, agentIds.toSet()), policy)
            }

        override fun editAgent(revision: String, action: String, id: String, code: String, uid: Int, certificate: String, serviceIds: Array<String>) =
            manage { policy ->
                if (revision != approvals.revision || !acceptsAnybody) return@manage "gone"
                val selected = serviceIds.toSet()
                val available = snapshot.entries.keys
                when (action) {
                    "allow" -> if (acceptsAgents || acceptsGuests) policy.allow(id, code, selected, available) else Pairings.Outcome.GONE
                    "change" -> policy.change(id, selected, available)
                    "trust" -> policy.trust(AppIdentity(id, certificate), uid, selected, available)
                    else -> Pairings.Outcome.INVALID
                }.wire()
            }

        override fun allow(requestId: String, code: String, serviceIds: Array<String>) = manage { "gone" }
        override fun change(agentId: String, serviceIds: Array<String>) = manage { "gone" }
        override fun trust(packageName: String, uid: Int, certificate: String, serviceIds: Array<String>) = manage { "gone" }
        override fun deny(requestId: String, code: String) = manage { it.deny(requestId, code).wire() }
        override fun revoke(agentId: String) = manage { it.revoke(agentId).wire() }
        override fun restore(revokedId: String) = manage { it.restore(revokedId).wire() }
        override fun removeTrust(agentId: String) = manage { it.removeTrust(agentId).wire() }

        private fun Pairings.Outcome.wire() = name.lowercase()
    }
}

internal class SnapshotParts(private val now: () -> Long, private val schedule: (Runnable, Long) -> Boolean) {
    private class Entry(val text: String, val expires: Long)

    private val active = linkedMapOf<String, Entry>()
    private var cleanupScheduled = false

    @Synchronized
    fun start(text: String): String {
        if (text.length <= PART_LENGTH) return text
        val time = now()
        expire(time)
        if (text.length > MAX_LENGTH || active.size >= MAX_COUNT ||
            active.values.sumOf { it.text.length } + text.length > MAX_TOTAL_LENGTH) return ""
        val token = UUID.randomUUID().toString()
        if (token in active) return ""
        val header = buildJsonObject {
            put("snapshotToken", token)
            put("length", text.length)
        }.toString()
        if (!cleanupScheduled) {
            if (!scheduleCleanup(LIFETIME_MILLIS)) return ""
            cleanupScheduled = true
        }
        active[token] = Entry(text, time + LIFETIME_MILLIS)
        return header
    }

    @Synchronized
    fun read(token: String?, offset: Int): String {
        expire(now())
        val text = active[token]?.text ?: return ""
        if (offset !in text.indices) return ""
        val end = minOf(text.length, offset + PART_LENGTH)
        if (end == text.length) active.remove(token)
        return text.substring(offset, end)
    }

    private fun expire(time: Long) {
        active.values.removeAll { it.expires <= time }
    }

    private fun scheduleCleanup(delay: Long) = try {
        schedule(::cleanup, delay)
    } catch (_: RuntimeException) {
        false
    }

    @Synchronized
    private fun cleanup() {
        val time = now()
        expire(time)
        val next = active.values.firstOrNull()
        cleanupScheduled = next != null && scheduleCleanup(next.expires - time)
        if (!cleanupScheduled) active.clear()
    }

    private companion object {
        const val PART_LENGTH = 64 * 1024
        const val MAX_LENGTH = 8 * 1024 * 1024
        const val MAX_TOTAL_LENGTH = 2 * MAX_LENGTH
        const val MAX_COUNT = 4
        const val LIFETIME_MILLIS = 15_000L
    }
}
