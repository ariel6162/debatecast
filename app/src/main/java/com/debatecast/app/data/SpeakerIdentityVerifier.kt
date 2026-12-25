package com.debatecast.app.data

import com.debatecast.app.model.VoiceProvenance
import kotlin.math.sqrt

data class EmbeddedSegment(
    val segmentId: String,
    val sourceId: String,
    val wavPath: String,
    val previewWavPath: String = wavPath,
    val durationSec: Float,
    val snrDb: Float,
    val qualityScore: Float = 0f,
    val embedding: FloatArray,
    val provenance: VoiceProvenance
)

data class SpeakerCluster(
    val clusterId: Int,
    val members: List<EmbeddedSegment>,
    val centroid: FloatArray,
    val distinctSourceCount: Int,
    val avgIntraCosine: Float,
    val avgCrossSourceCosine: Float
)

sealed class VerificationDecision {
    data class Verified(
        val winningCluster: SpeakerCluster,
        val allClusters: List<SpeakerCluster>,
        val confidence: Float,
        val note: String
    ) : VerificationDecision()

    data class Ambiguous(
        val clusters: List<SpeakerCluster>,
        val reason: String
    ) : VerificationDecision()
}

/**
 * Pure speaker embedding math & cross-source identity verification.
 *
 * Implements the DebateCast 2.0 cross-source speaker intersection rule:
 * - Cluster candidate speech segments by average pairwise cosine similarity >= 0.65.
 * - Only a cluster recurring across >= 2 independent sources with cross-source cosine >= 0.65
 *   is automatically accepted as the target host.
 * - When zero clusters span >= 2 independent sources, or multiple clusters tie on independent
 *   source coverage (e.g. recurring duo co-hosts), returns [VerificationDecision.Ambiguous]
 *   so the UI launches the 5-second ear-check instead of silently cloning the wrong person.
 */
object SpeakerIdentityVerifier {

    const val DEFAULT_COSINE_THRESHOLD = 0.65f
    const val DEFAULT_MIN_INDEPENDENT_SOURCES = 2

    fun l2Norm(v: FloatArray): Float {
        var sumSq = 0.0
        for (x in v) sumSq += x * x
        return sqrt(sumSq).toFloat()
    }

    fun l2Normalize(v: FloatArray): FloatArray {
        val norm = l2Norm(v)
        if (norm < 1e-8f) return v.copyOf()
        return FloatArray(v.size) { i -> v[i] / norm }
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return 0f
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            val av = a[i].toDouble()
            val bv = b[i].toDouble()
            dot += av * bv
            normA += av * av
            normB += bv * bv
        }
        val denom = sqrt(normA) * sqrt(normB)
        if (denom < 1e-12) return 0f
        return (dot / denom).toFloat().coerceIn(-1f, 1f)
    }

    fun computeCentroid(vectors: List<FloatArray>): FloatArray {
        if (vectors.isEmpty()) return FloatArray(0)
        val dim = vectors.first().size
        if (dim == 0) return FloatArray(0)
        val acc = DoubleArray(dim)
        var count = 0
        for (v in vectors) {
            if (v.size != dim) continue
            val unit = l2Normalize(v)
            for (i in 0 until dim) acc[i] += unit[i].toDouble()
            count++
        }
        if (count == 0) return FloatArray(0)
        val mean = FloatArray(dim) { i -> (acc[i] / count).toFloat() }
        return l2Normalize(mean)
    }

    /**
     * Agglomerative average-linkage clustering with centroid consistency check.
     * Merges the most similar pair of clusters while their average cross-cluster cosine
     * and centroid cosine are both >= [cosineThreshold].
     */
    fun clusterSegments(
        segments: List<EmbeddedSegment>,
        cosineThreshold: Float = DEFAULT_COSINE_THRESHOLD
    ): List<SpeakerCluster> {
        val valid = segments.filter { it.embedding.isNotEmpty() && l2Norm(it.embedding) > 1e-6f }
            .map { it.copy(embedding = l2Normalize(it.embedding)) }
        if (valid.isEmpty()) return emptyList()

        val dim = valid.first().embedding.size
        val sameDim = valid.filter { it.embedding.size == dim }
        if (sameDim.isEmpty()) return emptyList()

        val groups = sameDim.map { mutableListOf(it) }.toMutableList()

        while (groups.size > 1) {
            var bestI = -1
            var bestJ = -1
            var bestSim = Float.NEGATIVE_INFINITY

            for (i in 0 until groups.size) {
                val centI = computeCentroid(groups[i].map { it.embedding })
                for (j in i + 1 until groups.size) {
                    val centJ = computeCentroid(groups[j].map { it.embedding })
                    val centroidSim = cosineSimilarity(centI, centJ)
                    if (centroidSim < cosineThreshold) continue

                    val avgPairSim = averageCrossClusterCosine(groups[i], groups[j])
                    if (avgPairSim >= cosineThreshold && avgPairSim > bestSim) {
                        bestSim = avgPairSim
                        bestI = i
                        bestJ = j
                    }
                }
            }

            if (bestI < 0 || bestJ < 0) break
            groups[bestI].addAll(groups[bestJ])
            groups.removeAt(bestJ)
        }

        val built = groups.map { members ->
            val centroid = computeCentroid(members.map { it.embedding })
            val distinctSources = members.map { it.sourceId }.distinct().size
            val avgIntra = averageIntraClusterCosine(members)
            val avgCross = averageCrossSourceCosine(members)
            SpeakerCluster(
                clusterId = 0,
                members = members.sortedByDescending {
                    cosineSimilarity(it.embedding, centroid) * 1.5f + (it.snrDb / 40f)
                },
                centroid = centroid,
                distinctSourceCount = distinctSources,
                avgIntraCosine = avgIntra,
                avgCrossSourceCosine = avgCross
            )
        }.sortedWith(
            compareByDescending<SpeakerCluster> { it.distinctSourceCount }
                .thenByDescending { it.avgCrossSourceCosine }
                .thenByDescending { it.members.size }
                .thenByDescending { it.members.maxOfOrNull { m -> m.snrDb } ?: 0f }
        )

        return built.mapIndexed { idx, cluster -> cluster.copy(clusterId = idx) }
    }

    /**
     * Evaluates cross-source speaker intersection across all embedded candidate segments.
     */
    fun verifyCrossSource(
        segments: List<EmbeddedSegment>,
        cosineThreshold: Float = DEFAULT_COSINE_THRESHOLD,
        minIndependentSources: Int = DEFAULT_MIN_INDEPENDENT_SOURCES
    ): VerificationDecision {
        if (segments.isEmpty()) {
            return VerificationDecision.Ambiguous(
                clusters = emptyList(),
                reason = "No clean speech segments with embeddings were available."
            )
        }

        val clusters = clusterSegments(segments, cosineThreshold)
        val qualified = clusters.filter {
            it.distinctSourceCount >= minIndependentSources &&
                it.avgCrossSourceCosine >= cosineThreshold
        }

        if (qualified.isEmpty()) {
            val totalSources = segments.map { it.sourceId }.distinct().size
            val reason = if (totalSources < minIndependentSources) {
                "Only $totalSources independent audio source(s) found; need >= $minIndependentSources for automatic verification. Please confirm by ear."
            } else {
                "No speaker cluster matched across >= $minIndependentSources independent sources (threshold cos >= ${"%.2f".format(cosineThreshold)}). Please confirm by ear."
            }
            return VerificationDecision.Ambiguous(clusters = clusters, reason = reason)
        }

        if (qualified.size == 1) {
            val winner = qualified.first()
            return VerificationDecision.Verified(
                winningCluster = winner,
                allClusters = clusters,
                confidence = winner.avgCrossSourceCosine,
                note = "Verified across ${winner.distinctSourceCount} independent sources (cos=${"%.2f".format(winner.avgCrossSourceCosine)}, ${winner.members.size} segments)."
            )
        }

        // Multiple clusters appeared across >= 2 independent sources (e.g. recurring podcast co-hosts)
        val top = qualified[0]
        val runnerUp = qualified[1]
        if (top.distinctSourceCount > runnerUp.distinctSourceCount) {
            return VerificationDecision.Verified(
                winningCluster = top,
                allClusters = clusters,
                confidence = top.avgCrossSourceCosine,
                note = "Verified dominant speaker across ${top.distinctSourceCount} independent sources (cos=${"%.2f".format(top.avgCrossSourceCosine)} vs runner-up ${runnerUp.distinctSourceCount} sources)."
            )
        }

        return VerificationDecision.Ambiguous(
            clusters = clusters,
            reason = "Multiple recurring speakers matched across ${top.distinctSourceCount} sources (possible co-hosts). Listen to 5s clips and tap the target host."
        )
    }

    private fun averageCrossClusterCosine(
        a: List<EmbeddedSegment>,
        b: List<EmbeddedSegment>
    ): Float {
        var sum = 0.0
        var count = 0
        for (sa in a) {
            for (sb in b) {
                sum += cosineSimilarity(sa.embedding, sb.embedding)
                count++
            }
        }
        return if (count == 0) 0f else (sum / count).toFloat()
    }

    private fun averageIntraClusterCosine(members: List<EmbeddedSegment>): Float {
        if (members.size < 2) return 1.0f
        var sum = 0.0
        var count = 0
        for (i in members.indices) {
            for (j in i + 1 until members.size) {
                sum += cosineSimilarity(members[i].embedding, members[j].embedding)
                count++
            }
        }
        return if (count == 0) 1.0f else (sum / count).toFloat()
    }

    private fun averageCrossSourceCosine(members: List<EmbeddedSegment>): Float {
        var sum = 0.0
        var count = 0
        for (i in members.indices) {
            for (j in i + 1 until members.size) {
                if (members[i].sourceId != members[j].sourceId) {
                    sum += cosineSimilarity(members[i].embedding, members[j].embedding)
                    count++
                }
            }
        }
        return if (count == 0) 0f else (sum / count).toFloat()
    }
}
