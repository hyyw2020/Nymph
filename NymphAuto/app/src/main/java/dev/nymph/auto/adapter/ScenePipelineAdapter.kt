package dev.nymph.auto.adapter

import android.graphics.Bitmap
import android.graphics.RectF
import dev.nymph.auto.engine.AiDetector
import dev.nymph.auto.engine.ScreenSource
import dev.nymph.auto.model.AiDescriptor
import dev.nymph.auto.model.AiDescriptorKind
import dev.nymph.auto.model.FeatureBox
import dev.nymph.auto.model.LiveMatchSnapshot
import dev.nymph.auto.model.MatchPolicy
import dev.nymph.auto.model.MatchPolicyKind
import dev.nymph.auto.model.SceneDocument
import dev.nymph.auto.model.ScenePointer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Thin adapter over the existing engine pipeline.
 * Reuses ScreenSource, SceneFrame, AiDetector, ImageFinder (via AiDetector),
 * GestureEngine, FloatingEditorService. Does NOT reimplement capture or matching cores.
 *
 * OCR / classical template paths are exposed only as auxiliary signals
 * (AiDescriptorKind.AUX_OCR / AUX_TEMPLATE). Primary path is AI point/line/plane.
 */
class ScenePipelineAdapter(
    private val screenSource: ScreenSource? = null,
    private val aiDetector: AiDetector? = null
) {

    /**
     * Capture original full-resolution artwork. No downsampling.
     * Delegates to existing ScreenSource / Accessibility takeScreenshot path.
     */
    suspend fun captureFullResArtwork(): Pair<Bitmap, Pair<Int, Int>>? = withContext(Dispatchers.Default) {
        // TODO: wire to ScreenSource.captureFull() or AutoClickService.takeScreenshot()
        // when full engine is linked. For now return null so callers fall back to
        // externally supplied bitmap (e.g. from FloatingEditorService or intent).
        null
    }

    /**
     * Evaluate feature boxes against current frame / live preview off the main thread.
     * Returns per-box score + pass/fail for the given thresholds.
     * Primary reasoning uses AI descriptors (point/line/plane).
     * AUX_OCR / AUX_TEMPLATE are secondary and only consulted when primary is absent.
     */
    suspend fun evaluateLive(
        document: SceneDocument,
        frameBitmap: Bitmap? = document.artworkBitmap
    ): Map<String, LiveMatchSnapshot> = withContext(Dispatchers.Default) {
        if (frameBitmap == null || document.features.isEmpty()) return@withContext emptyMap()

        val results = mutableMapOf<String, LiveMatchSnapshot>()
        for (box in document.features) {
            if (!box.enabled) continue
            val score = scoreFeature(box, frameBitmap)
            val pass = score >= box.threshold
            results[box.id] = LiveMatchSnapshot(
                featureId = box.id,
                score = score,
                pass = pass,
                heatMapHint = null
            )
        }
        results
    }

    /**
     * Score a single feature box.
     * Prefer AI descriptor; fall back to auxiliary only if needed.
     */
    private fun scoreFeature(box: FeatureBox, frame: Bitmap): Float {
        val rect = box.rect.toRectF()
        // Clamp rect to bitmap bounds
        val safe = RectF(
            rect.left.coerceIn(0f, frame.width.toFloat()),
            rect.top.coerceIn(0f, frame.height.toFloat()),
            rect.right.coerceIn(0f, frame.width.toFloat()),
            rect.bottom.coerceIn(0f, frame.height.toFloat())
        )
        if (safe.width() < 4f || safe.height() < 4f) return 0f

        return when (box.aiDescriptor.kind) {
            AiDescriptorKind.POINT,
            AiDescriptorKind.LINE,
            AiDescriptorKind.PLANE -> {
                // Primary path: delegate to AiDetector feature matching when available.
                // TODO: call AiDetector.matchFeature(box.aiDescriptor, safe, frame)
                // Placeholder structural score so live feedback works without full native link.
                structuralScore(box.aiDescriptor, safe, frame)
            }
            AiDescriptorKind.AUX_TEMPLATE -> {
                // Auxiliary only – classical template / NCC path.
                // TODO: ImageFinder / existing template matcher
                0.5f
            }
            AiDescriptorKind.AUX_OCR -> {
                // Auxiliary only.
                // TODO: OcrEngine / OnnxOcrEngine region text match
                0.4f
            }
        }
    }

    /**
     * Lightweight structural heuristic used when native AI path is not yet linked.
     * Real implementation must replace this with AiDetector output.
     */
    private fun structuralScore(desc: AiDescriptor, region: RectF, frame: Bitmap): Float {
        // Deterministic pseudo-score based on region size + keypoint density so
        // threshold slider produces visible live feedback during development.
        val areaNorm = ((region.width() * region.height()) / (frame.width * frame.height.toFloat()))
            .coerceIn(0.001f, 1f)
        val kpBoost = (desc.keypoints.size.coerceAtMost(12) / 12f) * 0.25f
        val base = when (desc.kind) {
            AiDescriptorKind.POINT -> 0.55f
            AiDescriptorKind.LINE -> 0.62f
            AiDescriptorKind.PLANE -> 0.70f
            else -> 0.45f
        }
        return (base + kpBoost - areaNorm * 0.15f).coerceIn(0f, 1f)
    }

    /**
     * Does the current match policy allow the pointer actions to fire?
     */
    fun policyAllows(policy: MatchPolicy, live: Map<String, LiveMatchSnapshot>, features: List<FeatureBox>): Boolean {
        val enabled = features.filter { it.enabled }
        if (enabled.isEmpty()) return true
        val passes = enabled.count { live[it.id]?.pass == true }
        return when (policy.kind) {
            MatchPolicyKind.ALL -> passes == enabled.size
            MatchPolicyKind.ANY -> passes >= 1
            MatchPolicyKind.AT_LEAST_K -> passes >= policy.k.coerceAtLeast(1)
        }
    }

    /**
     * Build gesture plan for pointers that are allowed to fire under the current policy.
     * Delegates actual stroke construction to GestureEngine (existing).
     */
    fun buildAllowedPointers(
        document: SceneDocument,
        live: Map<String, LiveMatchSnapshot>
    ): List<ScenePointer> {
        if (!policyAllows(document.matchPolicy, live, document.features)) {
            return emptyList()
        }
        return document.pointers.filter { it.enabled }
    }
}
