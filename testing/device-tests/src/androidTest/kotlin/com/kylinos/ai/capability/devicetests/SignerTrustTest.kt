package com.kylinos.ai.capability.devicetests

import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.kylinos.ai.capability.contract.sha256
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class SignerTrustTest {
    private val key = "capability_runtime_trusted_signers"
    private val fixture = "com.example.fixture.untrusted"

    @Test
    fun trustChangesWithInstalledFixtures() {
        val variant = InstrumentationRegistry.getArguments().getString("trustVariant")
        assumeTrue("Install alpha and separately signed untrusted, then pass -e trustVariant debug or release", variant != null)
        require(variant == "debug" || variant == "release")
        val info = Device.context.packageManager.getPackageInfo(fixture,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        val digest = sha256(info.signingInfo!!.apkContentsSigners.single().toByteArray())
        assertTrue("refusing to overwrite an existing trust list", Device.shell("settings get global $key") == "null")
        try {
            val written = try {
                Settings.Global.putString(Device.context.contentResolver, key, "invalid")
            } catch (_: SecurityException) {
                false
            }
            assertFalse("an ordinary app must not be able to edit trust", written)
            assertEquals("null", Device.shell("settings get global $key"))
            TestApp().use { app ->
                val pid = checkNotNull(Device.pid(RUNTIME))
                assertRejected(app)
                if (variant == "debug") {
                    checkReload(app, digest)
                } else {
                    Device.shell("settings put global $key $digest")
                    assertEquals(digest, Device.shell("settings get global $key"))
                    assertRejected(app)
                }
                assertEquals(pid, Device.pid(RUNTIME))
                TestApp("verify-instance").use { assertEquals(app.welcome.instanceId, it.welcome.instanceId) }
                Log.i("SignerTrustTest", "$variant pid=$pid instance=${app.welcome.instanceId}")
            }
        } finally {
            Device.shell("settings delete global $key")
            assertEquals("null", Device.shell("settings get global $key"))
        }
    }

    private fun assertRejected(app: TestApp) {
        val issues = app.sdk.discover(refresh = true, diagnostics = true).await().result!!.getValue("diagnostics").jsonArray
        assertTrue(issues.any { it.jsonObject.text("package") == fixture && it.jsonObject.text("code") == "UNTRUSTED" })
        assertAnswer("error CAPABILITY_UNAVAILABLE not_started", app.call("untrusted", "echo"))
    }

    private fun checkReload(app: TestApp, digest: String) {
        fun change(label: String, value: String?) {
            app.revisions.clear()
            val start = SystemClock.elapsedRealtime()
            Device.shell(if (value == null) "settings delete global $key" else "settings put global $key $value")
            assertNotNull("catalog change after $label", app.revisions.poll(10, TimeUnit.SECONDS))
            val latency = SystemClock.elapsedRealtime() - start
            val services = app.services()
            assertEquals(value != null, "fixture.untrusted" in services)
            assertEquals(value != null, "books" in services)
            if (value == null) assertAnswer("error CAPABILITY_UNAVAILABLE not_started", app.call("untrusted", "echo"))
            else assertOk(app.call("untrusted", "echo"))
            Log.i("SignerTrustTest", "$label catalogMs=$latency callMs=${SystemClock.elapsedRealtime() - start}")
        }

        change("add", "bad,$digest,1234")
        val count = Device.invocations("alpha")
        val stable = app.start("alpha", "work", """{"millis":4000}""")
        eventually("alpha is working") { Device.invocations("alpha") > count }
        val before = Device.invocations("untrusted")
        val revoked = app.start("untrusted", "work", """{"millis":15000}""", timeout = 20_000)
        eventually("untrusted is working") { Device.invocations("untrusted") > before }
        change("revoke", null)
        assertAnswer("unknown SERVICE_DISCONNECTED", revoked.await())
        assertFalse(stable.result.isDone)
        change("restore", digest)
        assertOk(stable.await())
    }
}
