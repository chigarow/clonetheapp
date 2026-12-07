package com.clonemyapp.core.pipeline

/** Clone inputs decided by the app layer before the pipeline runs. */
data class CloneSpec(
    val originalPackage: String,
    val clonePackage: String,
    val labelLiteral: String?,
    val keepOriginalLabel: Boolean,
)
