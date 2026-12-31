package com.kylinos.ai.capability.connection

import com.kylinos.ai.capability.RuntimeConfig
import com.kylinos.ai.capability.RuntimeCore
import com.kylinos.ai.capability.contract.FrameReader
import com.kylinos.ai.capability.contract.Frames
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.policy.Caller
import com.kylinos.ai.capability.policy.GUEST_UID
import com.kylinos.ai.capability.policy.Pairings
import com.kylinos.ai.capability.policy.Proof
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Entrance for agents in other apps and for virtual machines on the network. The first frame presents the
 * secret of the agent, or names one that was presented before. Everybody but an allowed agent gets one answer
 * and loses the stream, so waiting for the user takes no session.
 */
internal class AgentGate(
    private val core: RuntimeCore,
    private val config: RuntimeConfig,
    private val telemetry: Telemetry,
    private val pairings: Pairings,
) {
    /** Streams by UID that have no answer yet. */
    private val waiting = HashMap<Int, Int>()

    /** [uid] is the one the kernel reports for the peer, or [GUEST_UID]. */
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
                val reply = present(uid, frames, output, stream) ?: return
                caller = reply.caller
                Frames.write(output, Frames.PAIR_RESULT, buildJsonObject {
                    put("status", reply.status.name.lowercase())
                    reply.code?.let { put("code", it) }
                })
            } finally {
                timeout.cancel(false)
                leave(uid)
            }
            val limits = if (uid == GUEST_UID) config.copy(silenceMillis = config.guestSilenceMillis) else config
            caller?.let { GuestSession(core, limits, it.callerId, frames, output, stream, it).run() }
        } finally {
            caller?.let { pairings.release(it, stream) }
        }
    }

    private fun present(uid: Int, frames: FrameReader, output: OutputStream, stream: Closeable): Pairings.Reply? {
        val frame = frames.next() ?: return null
        val name = frame.body.string("name").orEmpty()
        val renew = frame.body.flag("renew")
        val checkOnly = frame.body.flag("checkOnly")
        return when (frame.type) {
            Frames.PAIR -> pairings.present(uid, frame.body.string("secret").orEmpty(), name, renew, checkOnly, stream)
            Frames.IDENTIFY -> {
                val digest = pairings.digestOf(frame.body.string("key").orEmpty()) ?: return Pairings.Reply(Pairings.Status.UNKNOWN)
                if (prove(digest, frame.body, frames, output)) pairings.presentDigest(uid, digest, name, renew, checkOnly, stream) else null
            }
            else -> null
        }
    }

    /**
     * Another program can take the address of the Runtime while that does not run, and any app can reach it. So the
     * Runtime shows first that it knows the secret, and then expects the same. The numbers of both sides are new on
     * every stream, so nothing that was overheard or asked elsewhere is of use.
     */
    private fun prove(digest: String, request: JsonObject, frames: FrameReader, output: OutputStream): Boolean {
        val theirs = request.string("nonce")?.takeIf(Proof::isNonce) ?: return false
        val own = Proof.newNonce()
        Frames.write(output, Frames.PROOF, buildJsonObject {
            put("nonce", own)
            put("proof", Proof.ofRuntime(digest, theirs, own))
        })
        val answer = frames.next()?.takeIf { it.type == Frames.PROOF }?.body?.string("proof") ?: return false
        return Proof.matches(answer, Proof.ofClient(digest, theirs, own)).also { if (!it) telemetry.count("agent_unproved") }
    }

    private fun JsonObject.flag(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull == true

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
