package com.clonetheapp.domain

/**
 * Suggests the next free clone package: appends 2, 3, 4... to [base], skipping
 * installed clones and the original package.
 */
object PackageNameGenerator {
    fun nextFree(base: String, installed: Set<String>): String =
        generateSequence(2) { it + 1 }.map { "$base$it" }.first { it !in installed }
}
