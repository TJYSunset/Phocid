package org.sunsetware.phocid.data

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.sunsetware.phocid.R

val NORMALIZATION_MIN_TRACKS = 10

enum class RecommendationMetric(val stringId: Int) {
    /** A: Plain Euclidean distance on the normalized feature vector. */
    EUCLIDEAN(R.string.recommendation_metric_euclidean),
    /** A': Cosine distance on the normalized feature vector. */
    COSINE(R.string.recommendation_metric_cosine),
    /**
     * C: PCA via a compact Jacobi eigensolver, then Euclidean distance in the reduced
     * principal-component space. Drops the noisy dimensions of the 23-vector, so two tracks that
     * are close for a good reason stay close instead of being pushed apart by noise.
     */
    PCA(R.string.recommendation_metric_pca),
    /**
     * G: Genre/artist blend. Starts from the cosine distance and adds a genre term plus an
     * artist-diversity term, so a radio session wanders across artists instead of stacking the same
     * one all the way down.
     */
    ARTIST_BLEND(R.string.recommendation_metric_artist_blend),
}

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

/**
 * Finds the tracks most similar to [seed]. The seed itself is always first in the result, followed
 * by up to [count] candidates sorted by distance.
 */
fun recommend(
    seed: Track,
    libraryIndex: LibraryIndex,
    analysisIndex: AnalysisIndex,
    excludeIds: Set<Long> = emptySet(),
    count: Int = 50,
    metric: RecommendationMetric = RecommendationMetric.EUCLIDEAN,
): List<Track> {
    if (analysisIndex.entries[seed.id]?.features == null) return emptyList()
    val candidates =
        libraryIndex.tracks.values.filter { track ->
            track.id != seed.id &&
                track.id !in excludeIds &&
                analysisIndex.entries[track.id]?.features != null
        }
    if (candidates.isEmpty()) return emptyList()
    val space = analyzeSpace(analysisIndex, libraryIndex, metric)
    val seedEntry = analysisIndex.entries.getValue(seed.id)
    val seedVector = space.vectorFor(seed.id, checkNotNull(seedEntry.features))
    val sorted =
        candidates
            .map { track ->
                val features = checkNotNull(analysisIndex.entries.getValue(track.id).features)
                val d =
                    distance(metric, seed, track, seedVector, space.vectorFor(track.id, features))
                d to track
            }
            .sortedBy { it.first }
    return listOf(seed) + sorted.take(count).map { it.second }
}

/**
 * Builds a "daily mix" out of [seeds] (e.g. the liked tracks). Each candidate is scored by its
 * distance to the nearest seed and at most [maxTracksPerArtist] tracks per artist are kept, so the
 * mix never collapses onto one artist even with the plain metrics.
 */
fun recommendFromSeeds(
    seeds: List<Track>,
    libraryIndex: LibraryIndex,
    analysisIndex: AnalysisIndex,
    count: Int = 50,
    metric: RecommendationMetric = RecommendationMetric.EUCLIDEAN,
    maxTracksPerArtist: Int = 5,
): List<Track> {
    if (seeds.isEmpty()) return emptyList()
    val validSeeds = seeds.filter { analysisIndex.entries[it.id]?.features != null }
    if (validSeeds.isEmpty()) return emptyList()
    val seedIds = validSeeds.map { it.id }.toSet()
    val candidates =
        libraryIndex.tracks.values.filter { track ->
            track.id !in seedIds && analysisIndex.entries[track.id]?.features != null
        }
    if (candidates.isEmpty()) return emptyList()
    val space = analyzeSpace(analysisIndex, libraryIndex, metric)
    val scored =
        candidates.map { candidate ->
            val candidateVector =
                space.vectorFor(
                    candidate.id,
                    checkNotNull(analysisIndex.entries.getValue(candidate.id).features),
                )
            var best = Double.MAX_VALUE
            for (seed in validSeeds) {
                val seedVector =
                    space.vectorFor(
                        seed.id,
                        checkNotNull(analysisIndex.entries.getValue(seed.id).features),
                    )
                val d = distance(metric, seed, candidate, seedVector, candidateVector)
                if (d < best) best = d
            }
            best to candidate
        }
    val artistCounts = mutableMapOf<String, Int>()
    return scored
        .sortedBy { it.first }
        .mapNotNull { (_, track) ->
            val artistCapped =
                track.artists.any { artist -> (artistCounts[artist] ?: 0) >= maxTracksPerArtist }
            if (artistCapped) {
                null
            } else {
                track.artists.forEach { artist ->
                    artistCounts[artist] = (artistCounts[artist] ?: 0) + 1
                }
                track
            }
        }
        .take(count)
}

// --- Shared scoring --------------------------------------------------------

/**
 * Precomputes everything that only depends on the whole library (normalization and, for the C
 * metric, the PCA projection) so it can be shared between [recommend] and [recommendFromSeeds].
 */
private data class RecommendationSpace(
    private val normalized: Map<Long, List<Float>>?,
    private val pcaProjection: Map<Long, List<Float>>?,
    private val metric: RecommendationMetric,
) {
    /**
     * The vector used for distance computation for the track with id [id]: the normalized vector,
     * or for the C metric its projection onto the principal components, falling back to the raw
     * features when normalization isn't available.
     */
    fun vectorFor(id: Long, rawFeatures: List<Float>): List<Float> {
        if (metric == RecommendationMetric.PCA) {
            return pcaProjection?.get(id) ?: normalized?.get(id) ?: rawFeatures
        }
        return normalized?.get(id) ?: rawFeatures
    }
}

private fun analyzeSpace(
    analysisIndex: AnalysisIndex,
    libraryIndex: LibraryIndex,
    metric: RecommendationMetric,
): RecommendationSpace {
    val analyzed =
        analysisIndex.entries.values.filter { entry ->
            entry.features != null && libraryIndex.tracks.containsKey(entry.id)
        }
    val normalized = if (analyzed.size >= NORMALIZATION_MIN_TRACKS) normalize(analyzed) else null
    val pcaProjection =
        if (metric == RecommendationMetric.PCA && normalized != null) {
            pcaProject(normalized, PCA_COMPONENT_COUNT)
        } else null
    return RecommendationSpace(normalized, pcaProjection, metric)
}

private fun distance(
    metric: RecommendationMetric,
    seed: Track,
    candidate: Track,
    seedVector: List<Float>,
    candidateVector: List<Float>,
): Double {
    return when (metric) {
        RecommendationMetric.EUCLIDEAN -> euclideanDistance(seedVector, candidateVector)
        RecommendationMetric.COSINE -> cosineDistance(seedVector, candidateVector)
        RecommendationMetric.PCA -> euclideanDistance(seedVector, candidateVector)
        RecommendationMetric.ARTIST_BLEND ->
            artistBlendedDistance(seed, candidate, cosineDistance(seedVector, candidateVector))
    }
}

private fun euclideanDistance(a: List<Float>, b: List<Float>): Double {
    var sum = 0.0
    for (i in 0 until minOf(a.size, b.size)) {
        val deviation = (a[i] - b[i]).toDouble()
        sum += deviation * deviation
    }
    return sqrt(sum)
}

private fun cosineDistance(a: List<Float>, b: List<Float>): Double {
    var dot = 0.0
    var normA = 0.0
    var normB = 0.0
    for (i in 0 until minOf(a.size, b.size)) {
        val x = a[i].toDouble()
        val y = b[i].toDouble()
        dot += x * y
        normA += x * x
        normB += y * y
    }
    val magnitude = sqrt(normA) * sqrt(normB)
    if (magnitude == 0.0) return Double.MAX_VALUE
    val similarity = dot / magnitude
    return 1.0 - similarity.coerceIn(-1.0, 1.0)
}

// --- C: PCA via a Jacobi eigensolver ---------------------------------------

private const val PCA_COMPONENT_COUNT = 6
private const val PCA_JACOBI_SWEEPS = 40
private const val PCA_CONVERGENCE = 1e-12

/**
 * Projects the normalized feature vectors onto their top [componentCount] principal components
 * using a compact Jacobi eigensolver (~40 lines). Keys are track ids; values are the coordinates in
 * the reduced space. The noisier tail of the feature vector is dropped entirely.
 */
private fun pcaProject(
    normalized: Map<Long, List<Float>>,
    componentCount: Int,
): Map<Long, List<Float>>? {
    if (normalized.isEmpty()) return null
    val dim = normalized.values.first().size
    val count = normalized.size

    val covariance = Array(dim) { DoubleArray(dim) }
    val means = DoubleArray(dim)
    normalized.values.forEach { vector ->
        for (i in 0 until dim) means[i] += (vector.getOrNull(i)?.toDouble() ?: 0.0)
    }
    for (i in 0 until dim) means[i] /= count
    normalized.values.forEach { vector ->
        val centered = DoubleArray(dim) { i -> (vector.getOrNull(i)?.toDouble() ?: 0.0) - means[i] }
        for (i in 0 until dim) {
            for (j in 0 until dim) covariance[i][j] += centered[i] * centered[j]
        }
    }
    for (i in 0 until dim) for (j in 0 until dim) covariance[i][j] /= count

    // Jacobi rotation sweeps. Afterwards the diagonal of the covariance holds the eigenvalues and
    // the columns of v hold the corresponding eigenvectors.
    val v = Array(dim) { i -> DoubleArray(dim) { j -> if (i == j) 1.0 else 0.0 } }
    for (sweep in 0 until PCA_JACOBI_SWEEPS) {
        var p = -1
        var q = -1
        var maxOff = 0.0
        for (i in 0 until dim) {
            for (j in i + 1 until dim) {
                val a = abs(covariance[i][j])
                if (a > maxOff) {
                    maxOff = a
                    p = i
                    q = j
                }
            }
        }
        if (p < 0 || maxOff < PCA_CONVERGENCE) break
        val phi = 0.5 * atan2(2 * covariance[p][q], covariance[q][q] - covariance[p][p])
        val c = cos(phi)
        val s = sin(phi)
        val app = covariance[p][p]
        val aqq = covariance[q][q]
        val apq = covariance[p][q]
        for (k in 0 until dim) {
            val akp = covariance[k][p]
            val akq = covariance[k][q]
            covariance[k][p] = c * akp - s * akq
            covariance[k][q] = s * akp + c * akq
        }
        covariance[p][p] = c * c * app - 2 * s * c * apq + s * s * aqq
        covariance[q][q] = s * s * app + 2 * s * c * apq + c * c * aqq
        covariance[p][q] = 0.0
        covariance[q][p] = 0.0
        for (k in 0 until dim) {
            covariance[p][k] = covariance[k][p]
            covariance[q][k] = covariance[k][q]
            val vkp = v[k][p]
            val vkq = v[k][q]
            v[k][p] = c * vkp - s * vkq
            v[k][q] = s * vkp + c * vkq
        }
    }

    val selected =
        (0 until dim).sortedByDescending { covariance[it][it] }.take(minOf(componentCount, dim))
    return normalized.mapValues { (id, vector) ->
        selected.map { k ->
            var projection = 0.0
            for (i in 0 until dim) {
                projection += ((vector.getOrNull(i)?.toDouble() ?: 0.0) - means[i]) * v[i][k]
            }
            projection.toFloat()
        }
    }
}

// --- G: Genre/artist blend --------------------------------------------------

private const val ARTIST_BLEND_SHARED_ARTIST_WEIGHT = 0.75
private const val ARTIST_BLEND_SHARED_GENRE_WEIGHT = 0.25

/**
 * Nudges [baseDistance]: sharing a genre pulls the pair slightly closer, while sharing an artist
 * pushes it apart, so a radio session wanders across artists instead of stacking the same one all
 * the way down.
 */
private fun artistBlendedDistance(seed: Track, candidate: Track, baseDistance: Double): Double {
    val sharedArtists = seed.artists.count { it in candidate.artists }
    val sharedGenres = seed.genres.count { it in candidate.genres }
    return baseDistance + sharedArtists * ARTIST_BLEND_SHARED_ARTIST_WEIGHT -
        sharedGenres * ARTIST_BLEND_SHARED_GENRE_WEIGHT
}
