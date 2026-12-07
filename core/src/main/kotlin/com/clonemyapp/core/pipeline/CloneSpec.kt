package com.clonemyapp.core.pipeline

/** Clone inputs decided by the app layer before the pipeline runs. */
data class CloneSpec(
    /** Must match the source's base member package; the pipeline derives this from the inspected source. */
    val originalPackage: String,
    val clonePackage: String,
    val labelLiteral: String?,
    val keepOriginalLabel: Boolean,
)
