package com.kylinos.ai.capability.devicetests

import android.content.pm.PackageManager
import com.kylinos.ai.capability.api.IAgentAccess
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.sha256
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** An app with another signature uses the client SDK. This needs neither root nor a permissive system. */
class AppAccessTest {
    @get:Rule val device = CleanDevice("alpha", "beta", "untrusted")

    @After
    fun removeTheApp() {
        Device.client("close")
        // The next run signs it with another key and could not update it.
        Device.uninstall("untrusted")
    }

    private fun IAgentAccess.rows(key: String) = json(readAll()).getValue(key).jsonArray.map { it.jsonObject }

    /** These snapshots are small enough for one part. */
    private fun IAgentAccess.readAll() = snapshot.also { check("snapshotToken" !in it) }
    private fun IAgentAccess.request(): JsonObject {
        eventually("the app asks") { rows("appRequests").isNotEmpty() }
        return rows("appRequests").single()
    }
    private fun IAgentAccess.allow(request: JsonObject, vararg services: String): String {
        // The app can ask before the Runtime has noticed the Services that were just installed.
        eventually("the Services are listed") { rows("services").map { it.text("id") }.containsAll(services.asList()) }
        return editAgent(
            revision(), "trust", request.text("packageName"), "", request.text("uid").toInt(), request.text("certificate"), arrayOf(*services),
        )
    }
    private fun state() = Device.client("state").getString("state")
    private fun becomes(state: String) = eventually("the client is $state", 15_000) { state() == state }
    private fun echo(service: String) = Device.client("echo", service).getString("outcome")

    @Test
    fun anAppWithAnotherSignatureUsesWhatTheUserAllows() {
        assertEquals(
            "it has no platform permission", PackageManager.PERMISSION_DENIED,
            Device.context.packageManager.checkPermission(ContractNames.PERMISSION_ACCESS_RUNTIME, "com.example.fixture.untrusted"),
        )
        Device.client("open")
        becomes("pending")
        assertEquals("a call does not wait for the user", "ACCESS_PENDING", echo("fixture.alpha"))
        manage { access ->
            val request = access.request()
            assertEquals("com.example.fixture.untrusted", request.text("packageName"))
            assertEquals("done", access.allow(request, "fixture.alpha"))
            becomes("connected")
            assertEquals("it was told once", 1, Device.client("state").getInt("asked"))
            val answer = Device.client("echo", "fixture.alpha")
            assertEquals("ok", answer.getString("outcome"))
            val id = access.rows("agents").single().text("id")
            assertEquals("\"$id\"", answer.getString("callerId"))
            assertEquals("CAPABILITY_UNAVAILABLE", echo("fixture.beta"))
            val files = Device.client("files", "fixture.alpha")
            assertTrue(files.getString("sent"), files.getString("sent")!!.contains(""""size":300000,"sha256":"${sha256(ByteArray(300_000) { 5 })}""""))
            assertEquals("private files reach an app of another signer", 300_000, files.getInt("received"))

            assertEquals("done", access.revoke(id))
            becomes("refused")
            assertEquals("PERMISSION_DENIED", echo("fixture.alpha"))
            Device.client("requestAccess")
            Thread.sleep(1_000)
            assertEquals("only the user can restore it", "refused", state())
            assertEquals("done", access.restore(id))
            Device.client("requestAccess")
            becomes("connected")
            assertEquals("ok", echo("fixture.alpha"))
        }
    }

    @Test
    fun aRefusedAppStaysQuietUntilTheUserWantsIt() {
        Device.client("open")
        manage { access ->
            assertEquals("done", access.deny(access.request().text("id"), ""))
            becomes("refused")
            Device.client("open")
            becomes("refused")
            assertTrue(access.rows("appRequests").isEmpty())
            Device.client("requestAccess")
            becomes("pending")
            assertEquals("done", access.allow(access.request(), "fixture.beta"))
            becomes("connected")
            assertEquals("ok", echo("fixture.beta"))

            // The grant is stored, so a new Runtime process lets the app in again.
            val before = Device.pid(RUNTIME)
            Device.shell("run-as $RUNTIME kill -9 $before")
            eventually("the Runtime is back", 20_000) { Device.pid(RUNTIME).let { it != null && it != before } && state() == "connected" }
            assertEquals("ok", echo("fixture.beta"))
        }
        assertFalse(state() == "pending")
    }
}
