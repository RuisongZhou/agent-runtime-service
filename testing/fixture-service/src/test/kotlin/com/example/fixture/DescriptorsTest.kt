package com.example.fixture

import com.kylinos.ai.capability.contract.DescriptorException
import com.kylinos.ai.capability.contract.InteractionMode.BATCH
import com.kylinos.ai.capability.contract.InteractionMode.JOB
import com.kylinos.ai.capability.contract.InteractionMode.SESSION
import com.kylinos.ai.capability.contract.InteractionMode.SUBSCRIPTION
import com.kylinos.ai.capability.contract.InteractionMode.UNARY
import com.kylinos.ai.capability.contract.RetryPolicy.READ_ONLY
import com.kylinos.ai.capability.contract.RetryPolicy.SAFE
import com.kylinos.ai.capability.contract.RetryPolicy.UNSAFE
import com.kylinos.ai.capability.contract.SessionRequirement
import com.kylinos.ai.capability.contract.UserInteraction
import com.kylinos.ai.capability.service.DescriptorBuilder
import java.io.File
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Generates the packaged descriptors with the SDK and checks them as the Runtime will. Run with
 * UPDATE_DESCRIPTORS=1 to write the files after a change.
 */
class DescriptorsTest {
    private val ui = "system.ui"

    private fun fixture(id: String, version: String) = DescriptorBuilder(id, version, "Fixture $id", "Test Service without business meaning")
        .capability("echo", "1.0", "Echo", UNARY, "schemas/any.json", retryPolicy = READ_ONLY, description = "Returns its input and the confirmed caller")
        .capability("work", "1.0", "Work", UNARY, "schemas/any.json", retryPolicy = READ_ONLY, cancellable = true, details = buildJsonObject { put("progress", true) })
        .capability("size", "1.0", "Size", UNARY, "schemas/size.json", retryPolicy = READ_ONLY)
        .capability("fail", "1.0", "Fail", UNARY, "schemas/any.json")
        .capability("record.put", "1.0", "Put record", UNARY, "schemas/text.json", retryPolicy = SAFE)
        .capability("record.count", "1.0", "Count records", UNARY, "schemas/any.json", retryPolicy = READ_ONLY)
        .capability("batch", "1.0", "Batch", BATCH, "schemas/batch.json", "schemas/batch-result.json")
        .capability("session.open", "1.0", "Open session", SESSION, "schemas/any.json", exclusiveResource = ui)
        .capability("session.act", "1.0", "Act", UNARY, "schemas/act.json", session = SessionRequirement.OPTIONAL, exclusiveResource = ui)
        .capability("session.close", "1.0", "Close session", UNARY, "schemas/any.json", session = SessionRequirement.REQUIRED)
        .capability("job.start", "1.0", "Start job", JOB, "schemas/any.json", retryPolicy = SAFE, cancellable = true)
        .capability("job.get", "1.0", "Get job", UNARY, "schemas/job.json", retryPolicy = READ_ONLY)
        .capability("job.ui", "1.0", "Exclusive job", JOB, "schemas/any.json", cancellable = true, exclusiveResource = ui)
        .capability("screen.show", "1.0", "Show screen", JOB, "schemas/any.json", interaction = UserInteraction.USER, exclusiveResource = ui)
        .capability("watch", "1.0", "Watch", SUBSCRIPTION, "schemas/any.json", retryPolicy = READ_ONLY)
        .capability("unwatch", "1.0", "Unwatch", UNARY, "schemas/any.json", retryPolicy = READ_ONLY)

    private fun DescriptorBuilder.files() = this
        .capability("file.get", "1.0", "Get file", UNARY, "schemas/any.json", description = "Returns a file")
        .capability("file.put", "1.0", "Put files", UNARY, "schemas/files.json", retryPolicy = READ_ONLY, description = "Tells what arrived")

    private val descriptors = mapOf(
        "alpha" to fixture("fixture.alpha", "1.0.0").files(),
        "alphaNext" to fixture("fixture.alpha", "2.0.0").files().capability("reverse", "1.0", "Reverse", UNARY, "schemas/text.json", retryPolicy = READ_ONLY),
        // Built with a newer SDK, see its manifest. One capability needs a resource this Runtime does not know.
        "beta" to fixture("fixture.beta", "1.0.0").capability("audio.play", "1.0", "Play", UNARY, "schemas/any.json", exclusiveResource = "system.audio")
            .capability("relay", "1.0", "Relay", UNARY, "schemas/any.json", cancellable = true),
        "raw" to DescriptorBuilder("fixture.raw", "1.0.0", "Raw fixture")
            .capability("act", "1.0", "Act", UNARY, "schemas/any.json", retryPolicy = UNSAFE, cancellable = true, exclusiveResource = ui)
            .capability("read", "1.0", "Read", UNARY, "schemas/any.json", retryPolicy = READ_ONLY),
        "duplicate" to fixture("fixture.alpha", "9.0.0"),
        "untrusted" to fixture("fixture.untrusted", "1.0.0"),
        "exposed" to fixture("fixture.exposed", "1.0.0"),
        "liar" to fixture("fixture.liar", "1.0.0"),
        "futureSpi" to fixture("fixture.future", "1.0.0"),
    )

    @Test
    fun packagedDescriptorsMatchTheirDefinitionAndPassValidation() {
        for ((flavor, builder) in descriptors) {
            val assets = File("src/$flavor/assets")
            val generated = File.createTempFile("descriptor", ".json").also(builder::writeTo)
            val packaged = File(assets, "capability/service.json")
            if (System.getenv("UPDATE_DESCRIPTORS") != null) {
                packaged.parentFile!!.mkdirs()
                generated.copyTo(packaged, overwrite = true)
            }
            assertEquals(flavor, generated.readText(), packaged.readText())
            // Schemas are shared by all flavors.
            val merged = File.createTempFile("assets", "").also { it.delete(); it.mkdirs() }
            File("src/main/assets").copyRecursively(merged, overwrite = true)
            assets.copyRecursively(merged, overwrite = true)
            if (flavor == "beta") {
                val problem = assertThrows(DescriptorException::class.java) { DescriptorBuilder.validate(merged, "capability/service.json") }
                assertTrue(problem.message!!, problem.message!!.contains("audio.play"))
            } else {
                DescriptorBuilder.validate(merged, "capability/service.json")
            }
        }
    }

    @Test
    fun theBrokenDescriptorIsBroken() {
        assertThrows(DescriptorException::class.java) { DescriptorBuilder.validate(File("src/broken/assets"), "capability/service.json") }
    }
}
