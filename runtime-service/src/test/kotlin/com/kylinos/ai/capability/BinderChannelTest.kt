package com.kylinos.ai.capability

import android.os.Binder
import android.os.RemoteException
import com.kylinos.ai.capability.android.RuntimeBinder.BinderChannel
import com.kylinos.ai.capability.api.IRuntimeClientCallback
import com.kylinos.ai.capability.api.IRuntimeEventReceiver
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.string
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BinderChannelTest {
    private val retries = ArrayDeque<() -> Unit>()
    private val delivered = mutableListOf<String>()
    private var busy: () -> Boolean = { true }
    private val receiver = object : IRuntimeEventReceiver.Default() {
        private val liveBinder = object : Binder() {
            override fun isBinderAlive() = true
        }

        override fun asBinder() = liveBinder

        override fun onEvent(event: ByteArray) {
            if (busy()) throw RemoteException()
            delivered.add("event:" + BoundedJson.parseObject(event).string("subscriptionId"))
        }

        override fun onSubscriptionClosed(notice: ByteArray) {
            if (busy()) throw RemoteException()
            delivered.add("closed:" + BoundedJson.parseObject(notice).string("subscriptionId"))
        }
    }
    private val callback = object : IRuntimeClientCallback.Default() {
        override fun onCatalogChanged(catalogRevision: String) {
            delivered.add("catalog:$catalogRevision")
        }
    }
    private val channel = BinderChannel(callback, receiver, { _, retry -> retries.addLast(retry) }, { _, reason -> error(reason) })

    private fun message(service: String, subscription: String) = buildJsonObject {
        put("serviceId", service)
        put("subscriptionId", subscription)
    }

    private fun resumeDelivery() {
        busy = { false }
        retries.removeFirst().invoke()
        assertTrue(retries.isEmpty())
    }

    @Test
    fun withdrawalDropsBusyAndQueuedEventsButPreservesRepliesOtherServicesAndEndNotices() {
        channel.event(message("first", "old"))
        channel.event(message("second", "keep"))
        channel.event(message("first", "queued"))
        channel.event(message("third", "also-withdrawn"))
        channel.subscriptionClosed(message("first", "old"))
        channel.catalogChanged("new")
        channel.withhold(setOf("first", "third"))
        channel.event(message("first", "new"))
        resumeDelivery()
        assertEquals(listOf("catalog:new", "event:keep", "closed:old", "event:new"), delivered)
    }

    @Test
    fun aRetryWithAnEmptyQueueDoesNotResendOrBlockFutureEvents() {
        channel.event(message("first", "old"))
        channel.withhold(setOf("first"))
        resumeDelivery()
        assertTrue(delivered.isEmpty())
        channel.event(message("first", "new"))
        assertEquals(listOf("event:new"), delivered)
    }

    @Test
    fun anEndNoticeHasItsOwnRetryBudgetAfterTheBusyEventIsRemoved() {
        channel.event(message("first", "old"))
        repeat(28) { retries.removeFirst().invoke() }
        channel.subscriptionClosed(message("first", "old"))
        channel.withhold(setOf("first"))
        retries.removeFirst().invoke()
        resumeDelivery()
        assertEquals(listOf("closed:old"), delivered)
    }

    @Test
    fun withdrawalDuringABusyRetryPreventsTheNextAttempt() {
        channel.event(message("first", "old"))
        channel.subscriptionClosed(message("first", "old"))
        val sending = CountDownLatch(1)
        val withdrawing = CountDownLatch(1)
        busy = {
            sending.countDown()
            assertTrue(withdrawing.await(3, TimeUnit.SECONDS))
            true
        }
        val retry = FutureTask(retries.removeFirst(), Unit)
        Thread(retry).start()
        assertTrue(sending.await(3, TimeUnit.SECONDS))
        withdrawing.countDown()
        channel.withhold(setOf("first"))
        retry.get(3, TimeUnit.SECONDS)
        resumeDelivery()
        assertEquals(listOf("closed:old"), delivered)
    }
}
