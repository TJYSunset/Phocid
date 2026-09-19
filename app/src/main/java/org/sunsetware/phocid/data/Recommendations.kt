package org.sunsetware.phocid.data

import kotlin.math.sqrt

val NORMALIZATION_MIN_TRACKS = 10

fun normalize(entries: List<AnalysisEntry>): Map<Long, List<Float>> {
    val analyzed = entries.mapNotNull { entry -> entry.features?.let { entry to it } }
    if (analyzed.isEmpty()) return emptyMap()
    val featureCount = analyzed.maxOf { it.second.size }
    if (featureCount == 0) return emptyMap()
    val means = DoubleArray(featureCount)
    val counts = IntArray(featureCount)
    for ((_, features) in analyzed) {
        for (i in 0 until featureCount) {
            means[i] += features.getOrNull(i)?.toDouble() ?: continue
            counts[i] += 1
        }
    }
    for (i in 0 until featureCount) {
        if (counts[i] != 0) means[i] /= counts[i]
    }
    val squaredDeviations = DoubleArray(featureCount)
    for ((_, features) in analyzed) {
        for (i in 0 until featureCount) {
            val value = features.getOrNull(i)?.toDouble() ?: continue
            val deviation = value - means[i]
            squaredDeviations[i] += deviation * deviation
        }
    }
    val stds =
        DoubleArray(featureCount) { i ->
            if (counts[i] == 0) 0.0 else sqrt(squaredDeviations[i] / counts[i])
        }
    return analyzed.associate { (entry, features) ->
        val normalized =
            DoubleArray(featureCount) { i ->
                val value = features.getOrNull(i)?.toDouble() ?: 0.0
                val std = stds[i]
                if (counts[i] == 0 || std == 0.0) 0.0 else (value - means[i]) / std
            }
        entry.id to normalized.map { it.toFloat() }
    }
}

fun recommend(
    seed: Track,
    libraryIndex: LibraryIndex,
    analysisIndex: AnalysisIndex,
    excludeIds: Set<Long> = emptySet(),
    count: Int = 50,
): List<Track> {
    if (analysisIndex.entries[seed.id]?.features == null) return emptyList()
    val candidates =
        libraryIndex.tracks.values.filter { track ->
            track.id != seed.id &&
                track.id !in excludeIds &&
                analysisIndex.entries[track.id]?.features != null
        }
    if (candidates.isEmpty()) return emptyList()
    val analyzedEntries =
        analysisIndex.entries.values.filter { entry ->
            entry.features != null && libraryIndex.tracks.containsKey(entry.id)
        }
    val normalized =
        if (analyzedEntries.size >= NORMALIZATION_MIN_TRACKS) normalize(analyzedEntries) else null
    val seedVector = normalized?.get(seed.id) ?: analysisIndex.entries[seed.id]!!.features!!
    val sorted =
        candidates
            .map { track ->
                val features = analysisIndex.entries[track.id]!!.features!!
                euclideanDistance(seedVector, normalized?.get(track.id) ?: features) to track
            }
            .sortedBy { it.first }
    return listOf(seed) + sorted.take(count).map { it.second }
}

private fun euclideanDistance(a: List<Float>, b: List<Float>): Double {
    var sum = 0.0
    for (i in 0 until minOf(a.size, b.size)) {
        val deviation = (a[i] - b[i]).toDouble()
        sum += deviation * deviation
    }
    return sqrt(sum)
}
