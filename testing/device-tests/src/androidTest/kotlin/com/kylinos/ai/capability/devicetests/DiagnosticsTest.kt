package com.kylinos.ai.capability.devicetests

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.kylinos.ai.capability.api.IRuntimeDiagnostics
import com.kylinos.ai.capability.contract.ContractNames
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun observeDiagnostics(block: (CompletableFuture<IRuntimeDiagnostics>) -> Unit) {
    val context = Device.context
    val intent = Intent().setClassName(RUNTIME, ContractNames.DIAGNOSTICS_COMPONENT)
    val result = CompletableFuture<IRuntimeDiagnostics>()
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            result.complete(IRuntimeDiagnostics.Stub.asInterface(service))
        }
        override fun onServiceDisconnected(name: ComponentName) = Unit
    }
    try {
        context.bindService(intent, connection, Context.BIND_WAIVE_PRIORITY or Context.BIND_NOT_FOREGROUND)
        block(result)
    } finally {
        context.unbindService(connection)
    }
}

class DiagnosticsTest {
    @Test
    fun observationDoesNotStartRuntime() {
        // A fixture left by an earlier test may be a caller itself, and callers start the Runtime again.
        Device.fixtures.forEach { Device.shell("am force-stop com.example.fixture.$it") }
        Device.shell("am force-stop $RUNTIME")
        observeDiagnostics { result ->
            Thread.sleep(1500)
            assertFalse(result.isDone)
            assertNull(Device.pid(RUNTIME))
            TestApp().use { app ->
                val reader = result.get(5, TimeUnit.SECONDS)
                val snapshot = json(checkNotNull(reader.getSnapshot(1)))
                assertEquals(app.welcome.instanceId, snapshot.text("instanceId"))
            }
        }
    }

    @Test
    fun snapshotAndForwardedBinder() {
        CleanDevice.prepare("alpha", "broken")
        TestApp().use { app ->
            app.services(refresh = true)
            observeDiagnostics { future ->
                val reader = future.get(5, TimeUnit.SECONDS)
                assertNull(reader.getSnapshot(999))
                fun snapshot() = checkNotNull(reader.getSnapshot(1))
                val initial = json(snapshot())
                assertEquals("1", initial.text("schemaVersion"))
                assertEquals(1, initial.getValue("issues").fixtureIssues("packageName").size)
                assertNull(Device.fixturePid("alpha"))
                val extras = Bundle().apply { putBinder("remote", reader.asBinder()) }
                assertTrue(Device.control("alpha", "readDiagnostics", extras = extras).getBoolean("denied"))
                assertOk(app.sdk.health("fixture.alpha").await())
                assertTrue(snapshot().contains("healthCheckedAt"))
                assertOk(app.call("alpha", "echo", """{"secret":"private-message"}"""))
                assertFalse((snapshot() + reader.getLog(0)).contains("private-message"))
                TestGuest().use { guest ->
                    assertTrue(snapshot().contains("test-vm"))
                    val millis = InstrumentationRegistry.getArguments().getString("consoleCallMillis")?.toLong() ?: 1500L
                    val pending = guest.start("alpha", "session.act", """{"millis":$millis}""", session = "private-session", timeout = 60000)
                    eventually("active call with a confirmed hold") {
                        val status = json(snapshot())
                        val holds = status.getValue("systemUi").jsonObject.getValue("holds").jsonArray
                        holds.any { it.jsonObject.text("confirmed") == "true" } &&
                            status.getValue("calls").jsonArray.any { it.jsonObject.text("phase") == "dispatched" }
                    }
                    val active = snapshot()
                    assertTrue(active.contains("dispatched"))
                    assertFalse(active.contains("private-session"))
                    Log.i("ConsoleTest", "active instance=${initial.text("instanceId")} request=${pending.first}")
                    assertOk(pending.second.get(65, TimeUnit.SECONDS))
                    assertEquals(initial.text("instanceId"), json(snapshot()).text("instanceId"))
                    Log.i("ConsoleTest", "completed instance=${initial.text("instanceId")} request=${pending.first} status=ok")
                }
                assertEquals("CAPABILITY_UNAVAILABLE", app.call("alpha", "missing").error?.code)
                assertTrue(snapshot().contains("CAPABILITY_UNAVAILABLE"))
            }
        }
    }
}
