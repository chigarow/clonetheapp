package com.clonetheapp.core.pipeline

/** Pinned clone stages, in pipeline order. */
enum class PipelineStage { OPEN, MANIFESTS, PLAN, PATCH, REBUILD, CHECK, KEYS, SIGN, PUBLISH }

/**
 * One completed pipeline step for a run-scoped observer. [member] names the
 * source member for per-member steps; [detail] carries short human text.
 * Core never formats timestamps; the observer does.
 */
data class PipelineEvent(
    val stage: PipelineStage,
    val member: String? = null,
    val detail: String? = null,
)
