package com.clonetheapp.domain

import com.clonetheapp.core.axml.RewritePlanBuilder

/** Android package-name validation: labels `[a-z][a-zA-Z0-9_]*`, at least two labels. */
object PackageNameValidator {
    private val label = Regex("[a-z][a-zA-Z0-9_]*")

    fun isValid(candidate: String): Boolean = candidate.isNotEmpty() &&
        candidate.split('.').let { it.size >= 2 && it.all(label::matches) }

    /** A clone package may not claim the platform-owned `android.` namespace. */
    fun isValidClonePackage(candidate: String): Boolean = isValid(candidate) &&
        !candidate.startsWith(RewritePlanBuilder.FRAMEWORK_PERMISSION_PREFIX)
}
