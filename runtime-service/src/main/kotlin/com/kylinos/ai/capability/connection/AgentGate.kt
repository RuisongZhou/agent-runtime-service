package com.kylinos.ai.capability.connection

import com.kylinos.ai.capability.RuntimeConfig
import com.kylinos.ai.capability.RuntimeCore
import com.kylinos.ai.capability.contract.FrameReader
import com.kylinos.ai.capability.contract.Frames
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.policy.Caller
import com.kylinos.ai.capability.policy.Pairings
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Entrance for agents in other apps. The first frame presents the secret of the agent. Everybody but an
 * allowed agent gets one answer and loses the stream, so waiting for the user takes no session.
 */
internal class AgentGate(
    private val core: RuntimeCore,
    private val config: RuntimeConfig,
    private val telemetry: Telemetry,
    private val pairings: Pairings,
) {
    /** Streams by UID that have no answer yet. */
    private val waiting = HashMap<Int, Int>()

    /** [uid] is the one the kernel reports for the peer. */
    fun accept(uid: Int, input: InputStream, output: OutputStream, stream: Closeable) {
        if (!enter(uid)) {
            telemetry.count("agent_crowded")
            stream.close()
            return
        }
        Thread({
            try {
                serve(uid, FrameReader(input.buffered()), output, stream)
            } catch (e: IOException) {
                telemetry.count("agent_stream_failed")
            } catch (e: RuntimeException) {
                // Any app can reach this point. It must not be able to end the process.
                telemetry.failure("agent_gate", e)
            } finally {
                stream.close()
            }
        }, "agent-gate").apply { isDaemon = true }.start()
    }

    private fun serve(uid: Int, frames: FrameReader, output: OutputStream, stream: Closeable) {
        var caller: Caller? = null
        try {
            val timeout = core.after(config.presentMillis, stream::close)
            try {
                val reply = present(uid, frames, stream) ?: return
                caller = reply.caller
                Frames.write(output, Frames.PAIR_RESULT, buildJsonObject {
                    put("status", reply.status.name.lowercase())
                    reply.code?.let { put("code", it) }
                })
            } finally {
                timeout.cancel(false)
                leave(uid)
            }
            caller?.let { GuestSession(core, config, it.callerId, frames, output, stream, it).run() }
        } finally {
            caller?.let { pairings.release(it, stream) }
        }
    }

    private fun present(uid: Int, frames: FrameReader, stream: Closeable): Pairings.Reply? {
        val frame = frames.next()
        if (frame?.type != Frames.PAIR) return null
        val renew = (frame.body["renew"] as? JsonPrimitive)?.booleanOrNull == true
        val checkOnly = (frame.body["checkOnly"] as? JsonPrimitive)?.booleanOrNull == true
        return pairings.present(uid, frame.body.string("secret").orEmpty(), frame.body.string("name").orEmpty(), renew, checkOnly, stream)
    }

    private fun enter(uid: Int): Boolean = synchronized(waiting) {
        val own = waiting[uid] ?: 0
        if (own >= MAX_WAITING_PER_UID || waiting.values.sum() >= MAX_WAITING) return false
        waiting[uid] = own + 1
        true
    }

    private fun leave(uid: Int) {
        synchronized(waiting) { waiting.merge(uid, -1) { a, b -> (a + b).takeIf { it > 0 } } }
    }

    private companion object {
        const val MAX_WAITING = 16
        const val MAX_WAITING_PER_UID = 4
    }
}
