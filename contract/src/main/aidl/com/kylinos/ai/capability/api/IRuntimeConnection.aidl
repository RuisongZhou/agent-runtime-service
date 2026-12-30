package com.kylinos.ai.capability.api;

/** One caller connection. Closing it, or the death of the callback, ends its calls and subscriptions. */
interface IRuntimeConnection {
    oneway void discover(in byte[] request);
    oneway void call(in byte[] request);
    oneway void getHealth(in byte[] request);
    oneway void cancel(in byte[] request);
    /** Flow control: the client has handled this many events of the subscription. */
    oneway void ackEvents(String serviceId, String subscriptionId, int count);
    oneway void close();
}
