package org.sunsetware.phocid.data

import kotlinx.serialization.Serializable

@Serializable
data class AnalysisEntry(
    val id: Long,
    val version: Long,
    val features: List<Float>?,
    val failed: Boolean = false,
)

@Serializable data class AnalysisIndex(val entries: Map<Long, AnalysisEntry> = emptyMap())
