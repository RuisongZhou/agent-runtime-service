package com.example.notes

import com.kylinos.ai.capability.contract.ContractVersion
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.RetryPolicy
import com.kylinos.ai.capability.contract.RuntimeResponse
import com.kylinos.ai.capability.service.DescriptorBuilder
import com.kylinos.ai.capability.service.JsonSchema
import java.io.File
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DescriptorTest {
    private val service = DescriptorBuilder.validate(File("src/main/assets"), "capability/service.json")

    private fun capability(id: String) = requireNotNull(service.find(id, ContractVersion(1, 0)))

    @Test fun descriptorIsValid() = assertTrue(service.isolated.isEmpty())

    @Test fun retryPoliciesMatchWhatTheCapabilitiesDo() {
        assertEquals(RetryPolicy.READ_ONLY, capability("search").retryPolicy)
        assertEquals(RetryPolicy.SAFE, capability("add").retryPolicy)
    }

    @Test fun schemasRejectBadInput() {
        val search = JsonSchema(capability("search").inputSchema)
        assertNull(search.firstProblem(buildJsonObject {}))
        assertNull(search.firstProblem(buildJsonObject { put("query", "牛奶") }))
        assertNotNull(search.firstProblem(buildJsonObject { put("limit", 21) }))
        val add = JsonSchema(capability("add").inputSchema)
        assertNull(add.firstProblem(buildJsonObject { put("text", "买牛奶") }))
        assertNotNull(add.firstProblem(buildJsonObject {}))
        assertNotNull(add.firstProblem(buildJsonObject { put("text", "x".repeat(501)) }))
    }

    @Test fun failuresAreNotAnEmptyList() {
        val denied = RuntimeResponse.notStarted("1", ErrorCodes.PERMISSION_DENIED, "denied")
        val lost = RuntimeResponse.unknown("2", ErrorCodes.CONNECTION_LOST, "lost")
        assertNull(noteTexts(denied))
        assertEquals("请在「Runtime 管理」里允许本应用使用记事", problemOf(denied))
        assertEquals("结果未知，可以再试一次", problemOf(lost))
    }
}
