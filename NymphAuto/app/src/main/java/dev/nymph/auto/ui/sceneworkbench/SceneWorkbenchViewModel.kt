package dev.nymph.auto.ui.sceneworkbench

import android.graphics.Bitmap
import android.graphics.RectF
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.nymph.auto.adapter.ScenePipelineAdapter
import dev.nymph.auto.model.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * ViewModel for the unified Scene Workbench.
 * Owns document, selection, live-match feedback (off main thread), and mutations.
 */
class SceneWorkbenchViewModel(
    private val pipeline: ScenePipelineAdapter = ScenePipelineAdapter()
) : ViewModel() {

    private val _state = MutableStateFlow(
        SceneWorkbenchState(
            document = SceneDocument(
                canvasWidthPx = 1280,
                canvasHeightPx = 2800
            )
        )
    )
    val state: StateFlow<SceneWorkbenchState> = _state.asStateFlow()

    private var liveJob: Job? = null

    fun loadDocument(doc: SceneDocument) {
        _state.value = SceneWorkbenchState(document = doc)
        scheduleLiveEval()
    }

    fun setArtwork(bitmap: Bitmap, path: String? = null) {
        // CRITICAL: keep full-res; never create a scaled display copy for logic.
        _state.update { s ->
            val d = s.document.copy(
                canvasWidthPx = bitmap.width,
                canvasHeightPx = bitmap.height,
                artworkPath = path ?: s.document.artworkPath
            )
            d.artworkBitmap = bitmap
            s.copy(document = d, isDirty = true)
        }
        scheduleLiveEval()
    }

    // ---- Pointer mutations -------------------------------------------------

    fun addPointer(x: Float, y: Float) {
        _state.update { s ->
            val nextIndex = (s.document.pointers.maxOfOrNull { it.index } ?: 0) + 1
            val p = ScenePointer(index = nextIndex, x = x, y = y)
            s.copy(
                document = s.document.copy(pointers = s.document.pointers + p),
                selectedPointerIds = setOf(p.id),
                selectedFeatureIds = emptySet(),
                isDirty = true
            )
        }
    }

    fun updatePointer(id: String, transform: (ScenePointer) -> ScenePointer) {
        _state.update { s ->
            s.copy(
                document = s.document.copy(
                    pointers = s.document.pointers.map { if (it.id == id) transform(it) else it }
                ),
                isDirty = true
            )
        }
    }

    fun deletePointers(ids: Set<String>) {
        _state.update { s ->
            val remaining = s.document.pointers.filterNot { it.id in ids }
                .mapIndexed { i, p -> p.copy(index = i + 1) }
            s.copy(
                document = s.document.copy(pointers = remaining),
                selectedPointerIds = emptySet(),
                isDirty = true
            )
        }
    }

    fun setPointerRange(id: String, range: ClickRange) {
        updatePointer(id) { it.copy(range = range) }
    }

    fun setPointerFireMode(id: String, mode: FireMode) {
        updatePointer(id) { it.copy(fireMode = mode) }
    }

    fun setPointerActions(id: String, actions: List<PointerAction>) {
        updatePointer(id) { it.copy(actions = actions) }
    }

    // ---- Feature mutations -------------------------------------------------

    fun addFeatureBox(rect: RectF) {
        _state.update { s ->
            val box = FeatureBox(
                label = "特征${s.document.features.size + 1}",
                rect = RectFSerializable.from(rect),
                aiDescriptor = AiDescriptor(kind = AiDescriptorKind.PLANE)
            )
            s.copy(
                document = s.document.copy(features = s.document.features + box),
                selectedFeatureIds = setOf(box.id),
                selectedPointerIds = emptySet(),
                isDirty = true
            )
        }
        scheduleLiveEval()
    }

    fun updateFeature(id: String, transform: (FeatureBox) -> FeatureBox) {
        _state.update { s ->
            s.copy(
                document = s.document.copy(
                    features = s.document.features.map { if (it.id == id) transform(it) else it }
                ),
                isDirty = true
            )
        }
        scheduleLiveEval()
    }

    fun moveResizeFeature(id: String, newRect: RectF) {
        updateFeature(id) { it.copy(rect = RectFSerializable.from(newRect)) }
    }

    fun setFeatureThreshold(id: String, threshold: Float) {
        updateFeature(id) { it.copy(threshold = threshold.coerceIn(0f, 1f)) }
    }

    fun setFeatureAiKind(id: String, kind: AiDescriptorKind) {
        updateFeature(id) { it.copy(aiDescriptor = it.aiDescriptor.copy(kind = kind)) }
    }

    fun deleteFeatures(ids: Set<String>) {
        _state.update { s ->
            s.copy(
                document = s.document.copy(features = s.document.features.filterNot { it.id in ids }),
                selectedFeatureIds = emptySet(),
                isDirty = true
            )
        }
        scheduleLiveEval()
    }

    // ---- Selection & modes -------------------------------------------------

    fun selectPointers(ids: Set<String>, additive: Boolean = false) {
        _state.update { s ->
            val next = if (additive) s.selectedPointerIds + ids else ids
            s.copy(selectedPointerIds = next, selectedFeatureIds = if (additive) s.selectedFeatureIds else emptySet())
        }
    }

    fun selectFeatures(ids: Set<String>, additive: Boolean = false) {
        _state.update { s ->
            val next = if (additive) s.selectedFeatureIds + ids else ids
            s.copy(selectedFeatureIds = next, selectedPointerIds = if (additive) s.selectedPointerIds else emptySet())
        }
    }

    fun clearSelection() {
        _state.update { it.copy(selectedPointerIds = emptySet(), selectedFeatureIds = emptySet()) }
    }

    fun setActionBindingMode(enabled: Boolean) {
        _state.update { it.copy(actionBindingMode = enabled) }
    }

    fun setMatchPolicy(policy: MatchPolicy) {
        _state.update { s ->
            s.copy(document = s.document.copy(matchPolicy = policy), isDirty = true)
        }
        scheduleLiveEval()
    }

    // ---- Live preview (off main thread) ------------------------------------

    private fun scheduleLiveEval() {
        liveJob?.cancel()
        liveJob = viewModelScope.launch {
            // Debounce rapid threshold drags
            delay(32)
            val doc = _state.value.document
            val live = pipeline.evaluateLive(doc)
            _state.update { s ->
                // Mirror pass/fail into feature boxes for canvas paint
                val updatedFeatures = s.document.features.map { f ->
                    val snap = live[f.id]
                    f.copy(livePassFail = snap?.pass)
                }
                s.copy(
                    document = s.document.copy(features = updatedFeatures),
                    liveMatches = live
                )
            }
        }
    }

    fun forceLiveEval() = scheduleLiveEval()

    fun currentAllowedPointers(): List<ScenePointer> {
        val s = _state.value
        return pipeline.buildAllowedPointers(s.document, s.liveMatches)
    }
}
