package com.example.fixture

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.View
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.contract.toUtf8
import com.kylinos.ai.capability.service.HoldLease
import java.io.File
import java.io.FileNotFoundException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Runs in its own process, like a system screen that a Service started. */
class HoldActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(View(this))
        if (intent.getBooleanExtra("finish", false)) finish()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("finish", false)) finish()
    }

    override fun onDestroy() {
        if (isFinishing) ActivityHold.clear(this)
        super.onDestroy()
    }
}

/** The hold that belongs to the open screen, kept on disk for the time after a Service crash. */
class ActivityHold(val holdId: String, val resourceId: String, val callerId: String, val sessionId: String) {
    companion object {
        private fun file(context: Context) = File(context.filesDir, "screen.json")

        fun write(context: Context, lease: HoldLease) = file(context).writeBytes(buildJsonObject {
            put("holdId", lease.holdId)
            put("resourceId", lease.resourceId)
            put("callerId", lease.callerId)
            put("sessionId", lease.sessionId)
        }.toUtf8())

        fun read(context: Context): ActivityHold? {
            val json = try {
                BoundedJson.parseObject(file(context).readBytes())
            } catch (e: FileNotFoundException) {
                return null
            }
            fun field(name: String) = json.string(name)!!
            return ActivityHold(field("holdId"), field("resourceId"), field("callerId"), field("sessionId"))
        }

        fun clear(context: Context) {
            file(context).delete()
        }
    }
}
