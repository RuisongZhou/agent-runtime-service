package com.kylinos.ai.capability.spi;

import android.os.ParcelFileDescriptor;

/**
 * A regular file that travels with a call or its result. The receiver gets a descriptor of its own and has to
 * close it. Copies of a descriptor share their position, so always read and write at explicit positions.
 */
parcelable AttachedFile {
    /** Unique within the message. The parameters or the result refer to the file by this name. */
    String name;
    @nullable String mimeType;
    /**
     * Only with a result: where the file is in shared storage, starting with the public directory, for example
     * "Download/report.pdf". A virtual machine that shares the directory can then use the file itself.
     */
    @nullable String publicPath;
    /** Must match the descriptor: true for read and write, false for read-only. */
    boolean writable;
    ParcelFileDescriptor content;
}
