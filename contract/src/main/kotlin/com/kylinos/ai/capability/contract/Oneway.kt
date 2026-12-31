package com.kylinos.ai.capability.contract

import android.os.IInterface
import android.os.RemoteException

/** What became of a oneway transaction. Nothing arrives unless it is [SENT]. */
@InternalCapabilityApi
enum class Delivery { SENT, BUSY, GONE }

/**
 * Sends a oneway transaction. When the receiver's Binder buffer is full the platform throws the same
 * DeadObjectException as for an ended process, at least for small messages, so the exception alone
 * does not tell whether trying again makes sense.
 */
@InternalCapabilityApi
inline fun sendOneway(target: IInterface, send: () -> Unit): Delivery = try {
    send()
    Delivery.SENT
} catch (e: RemoteException) {
    if (target.asBinder()?.isBinderAlive == true) Delivery.BUSY else Delivery.GONE
}
