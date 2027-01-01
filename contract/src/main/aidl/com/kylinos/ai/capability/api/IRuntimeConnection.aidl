package com.kylinos.ai.capability.api;

import android.os.ParcelFileDescriptor;
import com.kylinos.ai.capability.spi.AttachedFile;

/** One caller connection. Closing it, or the death of the callback, ends its calls and subscriptions. */
interface IRuntimeConnection {
    oneway void discover(in byte[] request);
    oneway void call(in byte[] request);
    oneway void getHealth(in byte[] request);
    oneway void cancel(in byte[] request);
    /** Flow control: the client has handled this many events of the subscription. */
    oneway void ackEvents(String serviceId, String subscriptionId, int count);
    oneway void close();
    /** Opens a file of a response to this connection. Null when it is not available, for whatever reason. */
    @nullable ParcelFileDescriptor openFile(String fileId);
    /** Like call, with files for the parameters marked with "x-file". */
    oneway void callWithFiles(in byte[] request, in AttachedFile[] files);
}
