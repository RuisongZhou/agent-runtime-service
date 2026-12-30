package com.example.fixture

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import com.kylinos.ai.capability.client.RuntimeClient
import com.kylinos.ai.capability.contract.Welcome
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonObject

/** An ordinary app with another signature that uses the client SDK. Tests steer it from outside. */
class ClientProvider : ContentProvider() {
    @Volatile private var state = "closed"
    private val asked = AtomicInteger()
    private var client: RuntimeClient? = null

    override fun call(method: String, arg: String?, extras: Bundle?) = Bundle().apply {
        when (method) {
            "open" -> {
                client?.close()
                asked.set(0)
                state = "connecting"
                client = RuntimeClient(context!!, "untrusted", object : RuntimeClient.Listener {
                    override fun onConnected(welcome: Welcome) { state = "connected" }
                    override fun onDisconnected() { state = "disconnected" }
                    override fun onAccessPending() {
                        asked.incrementAndGet()
                        state = "pending"
                    }
                    override fun onRefused(error: Exception) { state = "refused" }
                })
            }
            "state" -> {
                putString("state", state)
                putInt("asked", asked.get())
            }
            "requestAccess" -> client!!.requestAccess()
            // Without a session, like an app that is no agent.
            "echo" -> client!!.call(arg!!, "echo", "1.0", JsonObject(emptyMap())).result.get(20, TimeUnit.SECONDS).let {
                putString("outcome", it.error?.code ?: it.status.wire)
                putString("callerId", (it.result?.get("data") as? JsonObject)?.get("callerId")?.toString())
            }
            "close" -> client?.close()
            else -> throw IllegalArgumentException("unknown method $method")
        }
    }

    override fun onCreate() = true
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
