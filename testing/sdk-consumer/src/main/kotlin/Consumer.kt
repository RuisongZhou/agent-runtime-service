package dev.moss.example.consumer

import dev.moss.runtime.client.AgentRuntimeClient
import dev.moss.runtime.contract.InteractionMode
import dev.moss.runtime.service.DescriptorBuilder
import kotlinx.serialization.json.JsonObject

const val SERVICE_ID = "example.reader"

fun query(client: AgentRuntimeClient) = client.health(SERVICE_ID)

fun descriptor(): JsonObject = DescriptorBuilder(SERVICE_ID, "1.0.0", "Reader")
    .capability("read", "1.0", "Read", InteractionMode.UNARY, "input.json")
    .build()
