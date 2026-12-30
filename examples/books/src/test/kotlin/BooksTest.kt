package com.example.books

import com.kylinos.ai.capability.contract.ContractVersion
import com.kylinos.ai.capability.contract.RetryPolicy
import com.kylinos.ai.capability.service.DescriptorBuilder
import com.kylinos.ai.capability.service.JsonSchema
import java.io.File
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class BooksTest {
    @Test fun lookupIsRepeatable() {
        assertEquals("月球邮局", titleOf("B01"))
        assertNull(titleOf("missing"))
        assertEquals("月球邮局", titleOf("B01"))
    }

    @Test fun publishedSchemaAcceptsOnlyABoundedBookId() {
        val service = DescriptorBuilder.validate(File("src/main/assets"), "capability/service.json")
        val lookup = requireNotNull(service.find("book.lookup", ContractVersion(1, 0)))
        assertEquals(RetryPolicy.READ_ONLY, lookup.retryPolicy)
        val schema = JsonSchema(lookup.inputSchema)
        assertNull(schema.firstProblem(buildJsonObject { put("bookId", "B01") }))
        assertNotNull(schema.firstProblem(buildJsonObject {}))
        assertNotNull(schema.firstProblem(buildJsonObject { put("id", "B01") }))
        assertNotNull(schema.firstProblem(buildJsonObject { put("bookId", "x".repeat(17)) }))
    }
}
