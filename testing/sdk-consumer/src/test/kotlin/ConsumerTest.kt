package dev.moss.example.consumer

import dev.moss.runtime.contract.ContractVersion
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class ConsumerTest {
    @Test fun descriptorUsesPublishedContract() {
        val result = descriptor()
        assertEquals(JsonPrimitive(SERVICE_ID), result["serviceId"])
        assertEquals(JsonPrimitive(ContractVersion.SPI.toString()), result["spiVersion"])
    }
}
