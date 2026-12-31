package com.example.fixture

import android.content.Context
import com.kylinos.ai.capability.client.RuntimeClient
import com.kylinos.ai.capability.contract.CallStatus
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.service.CapabilityCall
import kotlinx.serialization.json.jsonObject

/** Needs another Service for its answer, and passes on how that went. */
class RelayService : FixtureService() {
    override fun onInvoke(call: CapabilityCall) {
        if (call.capability.id != "relay") return super.onInvoke(call)
        val input = call.payload.jsonObject
        clientOf(this).call(call, input.string("serviceId")!!, input.string("capabilityId")!!, "1.0", input.getValue("input")).result.thenAccept { response ->
            if (response.status == CallStatus.OK) call.complete(response.result!!.getValue("data"))
            else call.fail("RELAYED_${response.error?.code ?: ErrorCodes.INTERNAL}", response.error?.message, response.error?.execution)
        }
    }

    private companion object {
        private var client: RuntimeClient? = null

        @Synchronized
        fun clientOf(context: Context) = client ?: RuntimeClient(context.applicationContext, "relay").also { client = it }
    }
}
