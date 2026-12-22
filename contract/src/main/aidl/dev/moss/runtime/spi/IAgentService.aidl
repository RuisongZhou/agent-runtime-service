package dev.moss.runtime.spi;

import dev.moss.runtime.spi.CancelRequest;
import dev.moss.runtime.spi.IAgentCallback;
import dev.moss.runtime.spi.ICancelCallback;
import dev.moss.runtime.spi.IRuntimeControlCallback;
import dev.moss.runtime.spi.IRuntimeEventCallback;
import dev.moss.runtime.spi.InvokeRequest;
import dev.moss.runtime.spi.ResourceSnapshot;
import dev.moss.runtime.spi.ServiceDescriptor;
import dev.moss.runtime.spi.ServiceHealth;

/** Implemented by every Service. Only the AgentRuntimeService may call it. */
interface IAgentService {
    /** Lightweight: must not wait for business work. */
    ServiceDescriptor describe();

    /** Lightweight: must not wait for business work. */
    ServiceHealth getHealth();

    /** Validates, registers and submits. Work runs on the Service's own threads. */
    oneway void invoke(in InvokeRequest request, IAgentCallback callback);

    /**
     * Signals the target. Must not queue behind business work, and always answers, also when the
     * target is unknown: the Runtime uses that to learn that earlier requests have arrived.
     */
    oneway void cancel(in CancelRequest request, ICancelCallback callback);

    /** Called after every bind. Replaces callbacks from an earlier binding. */
    void setRuntimeCallbacks(IRuntimeControlCallback control, IRuntimeEventCallback events);

    /**
     * In-memory snapshot of holds. ready=false until recovery has finished.
     *
     * The Runtime gives up the holds of a Service whose process ended and does not come back in time.
     * A restarted process must therefore not act with a hold of an earlier one. It may only report
     * such a hold, for example because the screen it belongs to is still open.
     */
    ResourceSnapshot getResourceHolds();
}
