package com.clonetheapp.core.pipeline

/** Clone inputs decided by the app layer before the pipeline runs. */
data class CloneSpec(
    /** Caller-supplied; the pipeline does not derive it. Must match the source's base member package. */
    val originalPackage: String,
    val clonePackage: String,
    val labelLiteral: String?,
    val keepOriginalLabel: Boolean,
)
