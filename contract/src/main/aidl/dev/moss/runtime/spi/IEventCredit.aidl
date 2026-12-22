package dev.moss.runtime.spi;

/** Lets the sender bound the number of undelivered events on the event callback. */
oneway interface IEventCredit {
    void onEventsHandled(int count);
}
