package com.kylinos.ai.capability.spi;

import com.kylinos.ai.capability.spi.CancelRequest;
import com.kylinos.ai.capability.spi.ICapabilityCallback;
import com.kylinos.ai.capability.spi.ICancelCallback;
import com.kylinos.ai.capability.spi.IRuntimeControlCallback;
import com.kylinos.ai.capability.spi.IRuntimeEventCallback;
import com.kylinos.ai.capability.spi.InvokeRequest;
import com.kylinos.ai.capability.spi.ResourceSnapshot;
import com.kylinos.ai.capability.spi.ServiceDescriptor;
import com.kylinos.ai.capability.spi.ServiceHealth;

/**
 * Implemented by every Service. Only the RuntimeService may call it.
 *
 * Once released, methods and parcelable fields are only ever added at the end. Before calling a method that
 * was added later, check that the interface version of the binding contains it.
 */
interface ICapabilityService {
    /** Lightweight: must not wait for business work. */
    ServiceDescriptor describe();

    /** Lightweight: must not wait for business work. */
    ServiceHealth getHealth();

    /** Validates, registers and submits. Work runs on the Service's own threads. */
    oneway void invoke(in InvokeRequest request, ICapabilityCallback callback);

    /**
     * Signals the target. Must not queue behind business work, and always answers, also when the
     * target is unknown: the Runtime uses that to learn that earlier requests have arrived.
     */
    oneway void cancel(in CancelRequest request, ICancelCallback callback);

    /**
     * Called after every bind and before any invocation. Replaces callbacks from an earlier binding.
     * interfaceVersion is the highest version both sides support. Neither side uses anything newer.
     */
    void setRuntimeCallbacks(int interfaceVersion, IRuntimeControlCallback control, IRuntimeEventCallback events);

    /**
     * In-memory snapshot of holds. ready=false until recovery has finished.
     *
     * The Runtime gives up the holds of a Service whose process ended and does not come back in time.
     * A restarted process must therefore not act with a hold of an earlier one. It may only report
     * such a hold, for example because the screen it belongs to is still open.
     */
    ResourceSnapshot getResourceHolds();
}
