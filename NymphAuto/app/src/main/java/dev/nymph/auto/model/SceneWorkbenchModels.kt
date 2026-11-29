package dev.nymph.auto.model

import android.graphics.Bitmap
import android.graphics.RectF
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.util.UUID

/**
 * Scene Workbench data model (v3.3.0).
 *
 * Contract:
 * - Original full-resolution artwork is stored and displayed; never downsampled for editing.
 * - Pointers 1..N independently draggable, own range, add/delete, own actions, simultaneous|independent.
 * - Multiple feature boxes, multi-select, independently movable/resizable (scale+aspect)/deletable.
 * - Per-pointer gating via MatchPolicy (ALL | ANY | AT_LEAST_K) on current frame / live preview.
 * - AI point/line/plane is primary; threshold + live pass/fail feedback; OCR/template auxiliary only.
 */

@Serializable
enum class FireMode {
    SIMULTANEOUS,
    INDEPENDENT
}

@Serializable
enum class ClickShape {
    CIRCLE,
    RECT
}

@Serializable
data class ClickRange(
    val radiusPx: Float = 24f,
    val shape: ClickShape = ClickShape.CIRCLE,
    val widthPx: Float = 48f,
    val heightPx: Float = 48f
)

@Serializable
data class PointerAction(
    val id: String = UUID.randomUUID().toString(),
    val type: String = "TAP",           // TAP | LONG_PRESS | SWIPE | CUSTOM
    val holdMs: Long = 50L,
    val extra: Map<String, String> = emptyMap()
)

@Serializable
data class ScenePointer(
    val id: String = UUID.randomUUID().toString(),
    val index: Int,                     // 1-based display ①②③…
    val x: Float,
    val y: Float,
    val range: ClickRange = ClickRange(),
    val actions: List<PointerAction> = listOf(PointerAction()),
    val fireMode: FireMode = FireMode.INDEPENDENT,
    val enabled: Boolean = true
)

@Serializable
enum class AiDescriptorKind {
    POINT,
    LINE,
    PLANE,
    AUX_TEMPLATE,   // auxiliary only
    AUX_OCR         // auxiliary only
}

@Serializable
data class AiDescriptor(
    val kind: AiDescriptorKind = AiDescriptorKind.PLANE,
    val keypoints: List<Pair<Float, Float>> = emptyList(),  // normalized 0..1 inside box
    val descriptorBlobId: String? = null,                   // opaque id into feature store
    val notes: String = ""
)

@Serializable
data class FeatureBox(
    val id: String = UUID.randomUUID().toString(),
    val label: String = "",
    val rect: RectFSerializable,        // absolute px on full-res canvas
    val aiDescriptor: AiDescriptor = AiDescriptor(),
    val threshold: Float = 0.72f,       // 0..1
    val livePassFail: Boolean? = null,  // runtime only; not persisted
    val enabled: Boolean = true
)

@Serializable
data class RectFSerializable(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    fun toRectF(): RectF = RectF(left, top, right, bottom)
    companion object {
        fun from(r: RectF) = RectFSerializable(r.left, r.top, r.right, r.bottom)
    }
}

@Serializable
enum class MatchPolicyKind {
    ALL,
    ANY,
    AT_LEAST_K
}

@Serializable
data class MatchPolicy(
    val kind: MatchPolicyKind = MatchPolicyKind.ALL,
    val k: Int = 1
)

/**
 * Full scene document. Bitmap is held transiently at edit time; on disk only the
 * full-res PNG/JPEG path (or blob id) is stored. Never downsample for the editor.
 */
@Serializable
data class SceneDocument(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "Scene",
    val canvasWidthPx: Int,             // e.g. 1280
    val canvasHeightPx: Int,            // e.g. 2800
    val artworkPath: String? = null,    // absolute or app-private path to original full-res image
    val pointers: List<ScenePointer> = emptyList(),
    val features: List<FeatureBox> = emptyList(),
    val matchPolicy: MatchPolicy = MatchPolicy(),
    val schemaVersion: Int = 2
) {
    @Transient
    var artworkBitmap: Bitmap? = null   // full-res, editor only; never scale for display logic
}

/** Live match result produced off main thread for threshold feedback. */
data class LiveMatchSnapshot(
    val featureId: String,
    val score: Float,
    val pass: Boolean,
    val heatMapHint: FloatArray? = null // optional low-res heat for overlay
)

data class SceneWorkbenchState(
    val document: SceneDocument,
    val selectedPointerIds: Set<String> = emptySet(),
    val selectedFeatureIds: Set<String> = emptySet(),
    val actionBindingMode: Boolean = false,
    val liveMatches: Map<String, LiveMatchSnapshot> = emptyMap(),
    val isDirty: Boolean = false
)
