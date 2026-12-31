package com.kylinos.ai.capability.contract

/**
 * Public only because the Runtime and the SDKs are separate modules. Apps cannot use it without opting in,
 * and it may change in every version. Everything else in this module follows the version rules of the SDK.
 */
@RequiresOptIn("Shared by the Runtime and the SDKs only. It may change in every version.", RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS, AnnotationTarget.CONSTRUCTOR, AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY, AnnotationTarget.TYPEALIAS,
)
annotation class InternalCapabilityApi
