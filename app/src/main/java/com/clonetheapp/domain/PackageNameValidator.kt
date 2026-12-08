package com.clonetheapp.domain

/** Android package-name validation: labels `[a-z][a-zA-Z0-9_]*`, at least two labels. */
object PackageNameValidator {
    private val label = Regex("[a-z][a-zA-Z0-9_]*")

    fun isValid(candidate: String): Boolean = candidate.isNotEmpty() &&
        candidate.split('.').let { it.size >= 2 && it.all(label::matches) }
}
