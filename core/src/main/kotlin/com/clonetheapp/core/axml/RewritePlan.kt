package com.clonetheapp.core.axml

/** Set-wide maps are supplied by the planner. Label policy applies only to the base manifest. */
data class RewritePlan(
    val originalPackage: String,
    val clonePackage: String,
    val authorityMap: Map<String, String>,
    val permissionMap: Map<String, String>,
    val labelLiteral: String? = null,
    val keepOriginalLabel: Boolean = false,
)
