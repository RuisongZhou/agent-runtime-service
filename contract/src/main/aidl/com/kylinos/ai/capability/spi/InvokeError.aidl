package com.kylinos.ai.capability.spi;

parcelable InvokeError {
    String invocationId;
    String code;
    @nullable String message;
    /** not_started, partial or executed. Null means the impact is unknown. */
    @nullable String execution;
    /** Optional business detail, for example per-item results of a partial batch. */
    @nullable String encoding;
    @nullable byte[] result;
    /** released, reserved or active. Required when the request carried a holdId. */
    @nullable String holdState;
}
