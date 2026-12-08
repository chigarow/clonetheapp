package com.clonetheapp.core.error

class CloneException(
    val code: ErrorCode,
    val member: String? = null,
    val detail: String? = null,
) : Exception(detail ?: code.message) {
    override fun toString(): String = buildString {
        append(code.id)
        if (detail != null) append(": ").append(detail)
        if (member != null) append(" (").append(member).append(')')
    }
}
