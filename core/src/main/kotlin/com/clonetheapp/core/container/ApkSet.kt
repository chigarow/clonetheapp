package com.clonetheapp.core.container

import java.io.File

/**
 * Validated-domain holder constructed only by readers AFTER input validation.
 * Untrusted input must never reach this constructor. IllegalArgumentException
 * indicates a programmer error, not a user-facing validation rejection.
 * Each member corresponds to the facts at the same index; null splitName marks the base.
 */
class ApkSet(members: List<File>, facts: List<MemberFacts>, val kind: ContainerKind) {
    val members: List<File> = members.toList()
    val facts: List<MemberFacts> = facts.toList()

    init {
        require(this.members.size == this.facts.size) { "Members and facts must align" }
        require(this.facts.count { it.splitName == null } == 1) { "Exactly one base is required" }
        val splitNames = this.facts.mapNotNull { it.splitName }
        require(splitNames.distinct().size == splitNames.size) { "Split names must be unique" }
    }

    val base: File get() = members[facts.indexOfFirst { it.splitName == null }]
    val splits: List<File> get() = members.filterIndexed { index, _ -> facts[index].splitName != null }
}
