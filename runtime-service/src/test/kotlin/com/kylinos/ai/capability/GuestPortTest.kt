package com.kylinos.ai.capability

import com.kylinos.ai.capability.android.inNetwork
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Test

class GuestPortTest {
    @Test
    fun onlyTheNetworkOfTheMachinesIsLetIn() {
        val own = InetAddress.getByName("11.99.3.2")
        for ((peer, expected) in listOf(
            "11.99.3.3" to true, "11.99.3.14" to true, "11.99.3.16" to false, "11.99.2.3" to false, "192.168.1.5" to false, "127.0.0.1" to false, "::1" to false,
        )) assertEquals(peer, expected, inNetwork(InetAddress.getByName(peer), own, 28))
        assertEquals(true, inNetwork(InetAddress.getByName("192.168.1.5"), own, 0))
        assertEquals(false, inNetwork(InetAddress.getByName("11.99.3.3"), own, 32))
    }
}
