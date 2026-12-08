// SPDX-License-Identifier: MIT
package dev.nymph.auto.ui.sceneworkbench

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.nymph.auto.core.design.SceneBoard
import dev.nymph.auto.core.design.SceneCanvas
import dev.nymph.auto.core.design.SceneCanvas.CanvasFeature
import dev.nymph.auto.core.design.SceneCanvas.CanvasPoint
import dev.nymph.auto.core.design.SceneCanvas.PointGesture
import dev.nymph.auto.core.log.RunLog
import dev.nymph.auto.core.model.Combine
import dev.nymph.auto.core.model.GlobalVerifyMethod
import dev.nymph.auto.core.model.Region
import dev.nymph.auto.core.model.Script
import dev.nymph.auto.core.vision.ImageFinder
import dev.nymph.auto.engine.ImageOps
import dev.nymph.auto.engine.toCoreImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.UUID

/** 校验结果（#7）：分值 / 阈值 / 通过 / 算法 / 错误原因，画布按此渲染，禁止只给颜色。 */
data class ValidationResult(
    val featureId: String,
    val scorePct: Int,
    val thresholdPct: Int,
    val passed: Boolean,
    /** 判分算法名（NCC / STRUCT），UI 明示，不冒充其它算法。 */
    val algorithm: String,
    val errorReason: String? = null,
)

/** 工作台单一 UI 状态（P1 单向流：Screen 只读，经 VM 方法变更）。 */
data class SceneWorkbenchUiState(
    val script: Script,
    val canvas: SceneCanvas = SceneCanvas(),
    val assets: Map<String, String> = emptyMap(),
    /** 同屏三态：0=拾取坐标，1=框特征，2=整图校验。 */
    val tab: Int = 0,
    val selectedFeature: Int = -1,
    val selectedPoint: Int = -1,
    val message: String = "",
    val grabbing: Boolean = false,
    /** 抓帧失败分类（null=无失败）；UI 据此给恢复动作而非笼统文案。 */
    val captureFailKind: SceneCaptureManager.FailKind? = null,
    val captureFailCode: Int = 0,
    val globalMethod: GlobalVerifyMethod = GlobalVerifyMethod.OFF,
    val globalSimilarity: Int = Script.DEFAULT_GLOBAL_VERIFY_SIMILARITY,
    /** 实时（预览）校验：周期抓帧 NCC 评分。 */
    val liveEnabled: Boolean = false,
    val liveResults: Map<String, ValidationResult> = emptyMap(),
    val liveGlobalScorePct: Int? = null,
    val liveAdvice: String = "",
    /** 最近一次预览帧时间戳；阈值/几何变更后置 stale，禁止冒充实时。 */
    val liveAtMs: Long = 0L,
    val liveStale: Boolean = true,
    /** 分组组合（沿用旧版两层 LogicGroup 编排）。 */
    val nestedEnabled: Boolean = false,
    val splitAt: Int = 1,
    val groupACombine: Combine = Combine.ALL,
    val groupBCombine: Combine = Combine.ALL,
) {
    /** 保存门槛：底图 + ≥1 点位 + ≥1 特征（与旧版一致，杜绝空画布降级）。 */
    val canSave: Boolean
        get() = canvas.hasBackground() && canvas.points.isNotEmpty() && canvas.features.isNotEmpty()
}

/**
 * 场景工作台 ViewModel（P1/P2）：把旧对话框已证通的全部业务逻辑迁入，
 * 挂到 core `SceneCanvas` 唯一真源（审计偏差 1）。所有变更经本类单一写入口，
 * Screen 只读状态。
 */
class SceneWorkbenchViewModel : ViewModel() {

    private val _state = MutableStateFlow(SceneWorkbenchUiState(script = Script()))
    val state: StateFlow<SceneWorkbenchUiState> = _state.asStateFlow()

    /** 底图 Bitmap（assets 解码；随 backgroundKey 更新）。Compose 只读绘制。 */
    private val _bgBitmap = MutableStateFlow<Bitmap?>(null)
    val bgBitmap: StateFlow<Bitmap?> = _bgBitmap.asStateFlow()

    /** 实时校验周期任务句柄。 */
    private var liveJob: Job? = null

    /** 保存回调（Activity 注册：publishSaved + setResult）。 */
    var saveListener: ((Script) -> Unit)? = null

    // ---- 装载 ---------------------------------------------------------------

    /** 从 EditorScreen 传入的脚本快照装载（WorkbenchSession.pendingScript）。 */
    fun loadScript(script: Script) {
        val canvas = script.canvas ?: SceneCanvas()
        _state.value = SceneWorkbenchUiState(
            script = script,
            canvas = canvas,
            assets = script.assets,
            globalMethod = script.globalMethod,
            globalSimilarity = script.globalVerifySimilarity,
            nestedEnabled = canvas.logicTree != null,
        )
        decodeBackground()
    }

    private fun decodeBackground() {
        val s = _state.value
        val bmp = if (s.canvas.backgroundKey.isBlank()) null
        else s.assets[s.canvas.backgroundKey]?.let { b64 ->
            runCatching {
                val bytes = Base64.decode(b64, Base64.NO_WRAP)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
        }
        _bgBitmap.value = bmp
    }

    // ---- #1 抓帧（经 SceneCaptureManager，页面内顶栏按钮触发） -----------------

    private var unregisterCapture: (() -> Unit)? = null

    /** Activity onStart 注册回调、onStop 注销；重建后新实例重新注册。 */
    fun bindCaptureCallbacks() {
        unregisterCapture?.invoke()
        unregisterCapture = SceneCaptureManager.addResultCallback { result ->
            if (result == null) {
                // 失败结构化归因：按 FailKind 决定 UI 恢复动作，而不是笼统文案。
                _state.value = _state.value.copy(
                    grabbing = false,
                    message = SceneCaptureManager.lastMessage,
                    captureFailKind = SceneCaptureManager.lastFailure?.kind,
                    captureFailCode = SceneCaptureManager.lastFailure?.code ?: 0,
                )
                return@addResultCallback
            }
            onFrameCaptured(result)
        }
    }

    /**
     * 应用后台（悬浮球）抓到的帧：工作台 onStart 消费 [SceneCaptureManager.consumePending]
     * 后调用。与页面内按钮路径共用同一落盘逻辑，保证两条抓帧通道行为一致。
     */
    fun applyCapturedFrame(result: SceneCaptureManager.CaptureResult) {
        onFrameCaptured(result)
    }

    fun unbindCaptureCallbacks() {
        unregisterCapture?.invoke()
        unregisterCapture = null
    }

    fun grabFrame() {
        if (_state.value.grabbing) return
        _state.value = _state.value.copy(grabbing = true, message = "", captureFailKind = null, captureFailCode = 0)
        SceneCaptureManager.capture()
    }

    private fun onFrameCaptured(result: SceneCaptureManager.CaptureResult) {
        val bmp = result.bitmap
        val s = _state.value
        if (!result.unique) {
            // 连续抓帧去重：同帧不重复入画布，避免误清空已标注的点位/特征。
            _state.value = s.copy(
                grabbing = false,
                message = "画面与上一次抓取一致，已跳过（保留现有标注）。",
            )
            return
        }
        val bos = ByteArrayOutputStream()
        val ok = bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        val b64 = if (ok) Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP) else ""
        if (b64.isEmpty()) {
            _state.value = s.copy(grabbing = false, message = "底图编码失败，请重试。")
            return
        }
        val key = SceneCanvas.BG_PREFIX + UUID.randomUUID().toString().replace("-", "").take(16)
        // 换底图即换场景：旧框坐标不再对应，清空（与旧版语义一致）。
        val nextCanvas = SceneCanvas(
            backgroundKey = key,
            widthPx = bmp.width,
            heightPx = bmp.height,
            rotation = 0,
            features = emptyList(),
            points = emptyList(),
            clickZone = Region(),
            pointX = 50.0,
            pointY = 50.0,
        )
        val nextAssets = s.assets.toMutableMap().apply { put(key, b64) }
        _state.value = s.copy(
            canvas = nextCanvas,
            assets = nextAssets,
            selectedFeature = -1,
            selectedPoint = -1,
            grabbing = false,
            captureFailKind = null,
            captureFailCode = 0,
            message = "已抓取原画质画布 ${bmp.width}×${bmp.height}px，已自动保存，可继续标注。",
        )
        _bgBitmap.value = bmp
        // 抓帧瞬间落盘：底图一到位就写回脚本（防丢失；不关闭工作台、不弹提示）。
        persist(auto = true)
    }

    // ---- 保存（P1 收敛：WorkbenchSaver 唯一写入口） ---------------------------

    /**
     * 保存当前画布到脚本。显式保存（保存按钮 / 返回键）与静默落盘（抓帧瞬间）
     * 共用本函数，经 [WorkbenchSaver.applySceneEdit] 与等价性单测共用同一编译链。
     */
    fun persist(auto: Boolean) {
        val s = _state.value
        if (!s.canvas.hasBackground()) return
        // 保存前为尚无模板的特征从底图裁一次原画质模板（与旧版保存条一致）。
        val withTemplates = ensureTemplates(s)
        _state.value = withTemplates
        val script = WorkbenchSaver.applySceneEdit(
            withTemplates.script, withTemplates.canvas, withTemplates.assets,
            withTemplates.globalMethod, withTemplates.globalSimilarity,
        )
        _state.value = _state.value.copy(script = script)
        saveListener?.invoke(script)
        if (!auto) {
            _state.value = _state.value.copy(message = "已保存。")
        }
    }

    /** 为无模板的特征补裁模板（更新 canvas + assets state）。 */
    private fun ensureTemplates(s: SceneWorkbenchUiState): SceneWorkbenchUiState {
        var assets = s.assets
        var features = s.canvas.features
        var changed = false
        s.canvas.features.forEachIndexed { i, f ->
            if (f.templateKey.isBlank()) {
                val (a, list) = cropTemplateIntoAssets(assets, features, i, f.region)
                assets = a
                features = list
                changed = true
            }
        }
        if (!changed) return s
        return s.copy(canvas = s.canvas.copy(features = features), assets = assets)
    }

    // ---- 模板裁剪（P2 迁移，与旧版 captureFeatureTemplate 同构） ---------------

    private fun cropTemplateIntoAssets(
        assets: Map<String, String>,
        features: List<CanvasFeature>,
        index: Int,
        rect: Region,
    ): Pair<Map<String, String>, List<CanvasFeature>> {
        val bmp = _bgBitmap.value ?: return assets to features
        val l = (rect.leftPct / 100.0 * bmp.width).toInt().coerceIn(0, bmp.width - 1)
        val t = (rect.topPct / 100.0 * bmp.height).toInt().coerceIn(0, bmp.height - 1)
        val r = (rect.rightPct / 100.0 * bmp.width).toInt().coerceIn(l + 1, bmp.width)
        val b = (rect.bottomPct / 100.0 * bmp.height).toInt().coerceIn(t + 1, bmp.height)
        val cut = runCatching { Bitmap.createBitmap(bmp, l, t, r - l, b - t) }.getOrNull()
            ?: return assets to features
        val b64 = try {
            val bos = ByteArrayOutputStream()
            if (cut.compress(Bitmap.CompressFormat.PNG, 100, bos))
                Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
            else ""
        } finally {
            if (cut !== bmp) runCatching { cut.recycle() }
        }
        if (b64.isEmpty()) return assets to features
        val key = SceneCanvas.FEAT_PREFIX + UUID.randomUUID().toString().replace("-", "").take(16)
        val nextAssets = assets.toMutableMap().apply { put(key, b64) }
        val nextFeatures = features.toMutableList()
        nextFeatures[index] = nextFeatures[index].copy(templateKey = key)
        return nextAssets to nextFeatures
    }

    /** 拖拽结束后按最终矩形裁原画质模板（画布回调入口，实时反馈特征框状态）。 */
    fun applyFeatureTemplate(index: Int, rect: Region) {
        val s = _state.value
        if (index !in s.canvas.features.indices) return
        val (assets, features) = cropTemplateIntoAssets(s.assets, s.canvas.features, index, rect)
        if (features === s.canvas.features) return
        _state.value = s.copy(canvas = s.canvas.copy(features = features), assets = assets)
        markLiveStale()
    }

    // ---- 特征框编辑（#4：clickZone 编辑入口已删除；#6：方向绑定已删除） ---------

    fun addFeature() {
        val s = _state.value
        if (!s.canvas.hasBackground()) {
            _state.value = s.copy(message = "请先抓取画布底图，再在图上框特征。")
            return
        }
        val seq = s.canvas.features.size + 1
        val id = "feat" + UUID.randomUUID().toString().take(8)
        val feat = CanvasFeature(
            id = id,
            label = "特征$seq",
            region = Region(5.0 + (seq - 1) * 2.0, 5.0, 25.0 + (seq - 1) * 2.0, 25.0),
            similarity = SceneBoard.DEFAULT_SIMILARITY,
            templateKey = "",
        )
        markLiveStale()
        _state.value = s.copy(
            canvas = s.canvas.copy(features = s.canvas.features + feat),
            selectedFeature = s.canvas.features.size,
            message = "已加特征$seq：拖到画面上稳定不变的元素，拖结束自动裁原画质模板。",
        )
        if (_state.value.nestedEnabled) rebuildLogicTree()
    }

    fun updateFeatureRect(index: Int, rect: Region) {
        val s = _state.value
        if (index !in s.canvas.features.indices) return
        val updated = s.canvas.features.toMutableList()
        updated[index] = updated[index].copy(region = rect)
        _state.value = s.copy(canvas = s.canvas.copy(features = updated))
        markLiveStale()
        if (_state.value.nestedEnabled) rebuildLogicTree()
    }

    fun updateFeatureSim(index: Int, sim: Int) {
        val s = _state.value
        if (index !in s.canvas.features.indices) return
        val updated = s.canvas.features.toMutableList()
        updated[index] = updated[index]
            .copy(similarity = sim.coerceIn(SceneBoard.MIN_SIMILARITY, SceneBoard.MAX_SIMILARITY))
        _state.value = s.copy(canvas = s.canvas.copy(features = updated))
        markLiveStale()
    }

    fun removeFeature(index: Int) {
        val s = _state.value
        if (index !in s.canvas.features.indices) return
        val f = s.canvas.features[index]
        val nextAssets = s.assets.toMutableMap()
            .apply { f.templateKey.takeIf { it.isNotBlank() }?.let { remove(it) } }
        markLiveStale()
        _state.value = s.copy(
            canvas = s.canvas.copy(features = s.canvas.features.filterIndexed { i, _ -> i != index }),
            assets = nextAssets,
            selectedFeature = -1,
        )
        if (_state.value.nestedEnabled) rebuildLogicTree()
    }

    fun selectFeature(index: Int) {
        _state.value = _state.value.copy(selectedFeature = index, selectedPoint = -1)
    }

    // ---- 分组组合（v3.2.0 LogicGroup 编排迁移） -------------------------------

    fun setNestedEnabled(enabled: Boolean) {
        _state.value = _state.value.copy(nestedEnabled = enabled)
        rebuildLogicTree()
    }

    fun setSplitAt(v: Int) {
        _state.value = _state.value.copy(splitAt = v)
        rebuildLogicTree()
    }

    fun setGroupCombine(groupA: Boolean, combine: Combine) {
        _state.value = if (groupA) _state.value.copy(groupACombine = combine)
        else _state.value.copy(groupBCombine = combine)
        rebuildLogicTree()
    }

    fun setOuterCombine(combine: Combine) {
        _state.value = _state.value.copy(canvas = _state.value.canvas.copy(combine = combine))
        rebuildLogicTree()
    }

    fun setMinCount(n: Int) {
        val s = _state.value
        _state.value = s.copy(
            canvas = s.canvas.copy(minCount = n.coerceIn(1, s.canvas.features.size.coerceAtLeast(1)))
        )
        rebuildLogicTree()
    }

    /** v3.2.0：把「A 组 / B 组 + 外层 combine」编成两层 LogicGroup 写回 canvas。 */
    private fun rebuildLogicTree() {
        val s = _state.value
        val size = s.canvas.features.size
        if (!s.nestedEnabled || size < 2) {
            _state.value = s.copy(canvas = s.canvas.copy(logicTree = null))
            return
        }
        val cut = s.splitAt.coerceIn(1, size - 1)
        fun group(ids: List<String>, combine: Combine) = SceneCanvas.LogicGroup(
            id = "g" + UUID.randomUUID().toString().take(6),
            combine = combine, minCount = 1,
            children = ids.map { SceneCanvas.LogicGroup.LogicTerm(featureId = it) },
        )
        val ids = s.canvas.features.map { it.id }
        val a = group(ids.take(cut), s.groupACombine)
        val b = group(ids.drop(cut), s.groupBCombine)
        val root = SceneCanvas.LogicGroup(
            id = "root", combine = s.canvas.combine, minCount = s.canvas.minCount,
            children = listOf(
                SceneCanvas.LogicGroup.LogicTerm(group = a),
                SceneCanvas.LogicGroup.LogicTerm(group = b),
            ),
        )
        _state.value = _state.value.copy(canvas = _state.value.canvas.copy(logicTree = root))
    }

    // ---- 点位编辑（#3 空态零 marker；旧版单落点仅旧脚本显示） ------------------

    fun addPoint() {
        val s = _state.value
        if (!s.canvas.hasBackground()) {
            _state.value = s.copy(message = "请先抓取画布底图，再拾取点击坐标。")
            return
        }
        val id = "p" + UUID.randomUUID().toString().take(8)
        // 稳定序号：取现有最大 ordinal +1，删除中间点后新增不复用/不重排旧号。
        val nextOrdinal = (s.canvas.points.maxOfOrNull { it.ordinal } ?: 0) + 1
        val point = CanvasPoint(
            id = id,
            label = "点位$nextOrdinal",
            x = s.canvas.pointX, y = s.canvas.pointY,
            xPx = -1, yPx = -1,
            ordinal = nextOrdinal,
            gesture = PointGesture.TAP,
        )
        _state.value = s.copy(
            canvas = s.canvas.copy(points = s.canvas.points + point),
            selectedPoint = s.canvas.points.size,
            selectedFeature = -1,
            message = "已添加点击坐标 ${s.canvas.points.size + 1}：在画布上拖动编号圆点定位。",
        )
    }

    fun updatePoint(index: Int, transform: (CanvasPoint) -> CanvasPoint) {
        val s = _state.value
        if (index !in s.canvas.points.indices) return
        val updated = s.canvas.points.toMutableList()
        updated[index] = transform(updated[index])
        _state.value = s.copy(canvas = s.canvas.copy(points = updated))
        markLiveStale()
    }

    /** 旧脚本单落点兼容分支（idx=-1）：直接写 canvas.pointX/pointY。 */
    fun updateLegacyPoint(x: Double, y: Double) {
        val s = _state.value
        _state.value = s.copy(canvas = s.canvas.copy(pointX = x, pointY = y))
        markLiveStale()
    }

    fun removePoint(index: Int) {
        val s = _state.value
        if (index !in s.canvas.points.indices) return
        _state.value = s.copy(
            canvas = s.canvas.copy(points = s.canvas.points.filterIndexed { i, _ -> i != index }),
            selectedPoint = -1,
        )
    }

    fun selectPoint(index: Int) {
        _state.value = _state.value.copy(selectedPoint = index, selectedFeature = -1)
    }

    // ---- 同屏三态与整图门 ------------------------------------------------------

    fun setTab(tab: Int) {
        _state.value = _state.value.copy(tab = tab.coerceIn(0, 2))
    }

    fun setGlobalMethod(method: GlobalVerifyMethod) {
        _state.value = _state.value.copy(globalMethod = method)
        markLiveStale()
    }

    fun setGlobalSimilarity(similarity: Int) {
        _state.value = _state.value.copy(globalSimilarity = similarity.coerceIn(1, 100))
        markLiveStale()
    }

    fun setMessage(message: String) {
        _state.value = _state.value.copy(message = message)
    }

    // ---- #7 预览校验（NCC，标注「预览」；阈值变更即 stale） ---------------------

    fun setLiveEnabled(enabled: Boolean) {
        _state.value = _state.value.copy(
            liveEnabled = enabled,
            liveResults = emptyMap(),
            liveGlobalScorePct = null,
            liveAdvice = "",
            liveStale = true,
        )
        if (enabled) startLiveLoop() else liveJob?.cancel()
    }

    /** 阈值/几何变更后标记过期；下一轮校验立即补算（stale 语义，不冒充实时）。 */
    private fun markLiveStale() {
        val s = _state.value
        if (!s.liveEnabled || s.canvas.features.isEmpty()) return
        _state.value = s.copy(liveStale = true)
    }

    private fun startLiveLoop() {
        liveJob?.cancel()
        liveJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive && _state.value.liveEnabled) {
                // stale 时立即补算，否则维持 2s 周期。
                val wait = if (_state.value.liveStale) 50L else 2000L
                delay(wait)
                if (!isActive || !_state.value.liveEnabled) break
                runLiveCycle()
            }
        }
    }

    private suspend fun runLiveCycle() {
        val s = _state.value
        val svc = dev.nymph.auto.engine.AutoClickService.live()
        if (svc == null) {
            withContext(Dispatchers.Main) {
                _state.value = _state.value.copy(
                    liveAdvice = "无障碍服务未连接，实时校验暂停。",
                    liveStale = true,
                )
            }
            return
        }
        val bmp = try {
            svc.screenshotBitmap()
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            RunLog.w("Workbench", "预览校验抓帧失败：${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (bmp == null || bmp.isRecycled) {
            withContext(Dispatchers.Main) {
                _state.value = _state.value.copy(
                    liveAdvice = "无法取帧（${svc.lastScreenshotError}），当前界面可能禁止截图，已暂停本轮校验。",
                    liveStale = true,
                )
            }
            return
        }
        try {
            val screen = bmp.toCoreImage()
            val bgB64 = s.assets[s.canvas.backgroundKey]?.takeIf { it.isNotBlank() }
            // 整图门预览：底图 vs 当前帧全域 NCC（#7：与运行期 globalFingerprint 同源，
            // 明确标注「预览校验」，不冒充运行通过）。
            val globalPct = bgB64?.let { b64 ->
                ImageOps.decodeBase64(b64)?.let { tpl ->
                    val g = ImageFinder.bestScore(screen, tpl, 0.0, 0.0, 100.0, 100.0, 0.0, 1.0)
                    (g * 100.0).toInt().coerceIn(0, 100)
                }
            }
            // 逐特征 ROI NCC：只对已裁模板的特征判分（与运行链同一原语）。
            val results = mutableMapOf<String, ValidationResult>()
            for (f in s.canvas.features) {
                val b64 = s.assets[f.templateKey]?.takeIf { it.isNotBlank() } ?: continue
                val tpl = ImageOps.decodeBase64(b64) ?: continue
                val score = ImageFinder.bestScore(
                    screen, tpl,
                    f.region.leftPct, f.region.topPct, f.region.rightPct, f.region.bottomPct,
                    0.0, 1.0,
                )
                val pct = (score * 100.0).toInt().coerceIn(0, 100)
                results[f.id] = ValidationResult(
                    featureId = f.id,
                    scorePct = pct,
                    thresholdPct = f.similarity,
                    passed = pct >= f.similarity,
                    algorithm = f.matchEngine.name,
                )
            }
            // 阈值判定带：目标分 vs 干扰分，喂可解释建议（沿用旧版口径）。
            var advice = ""
            for (f in s.canvas.features) {
                val target = (results[f.id]?.scorePct ?: 0) / 100.0
                val runner = results.filterKeys { it != f.id }
                    .map { it.value.scorePct }
                    .maxOrNull()?.let { it / 100.0 } ?: -1.0
                val band = SceneBoard.thresholdBand(target, runner)
                if (band.separable) advice += "特征${f.label.ifBlank { f.id.takeLast(4) }}：${band.advice} "
            }
            withContext(Dispatchers.Main) {
                _state.value = _state.value.copy(
                    liveResults = results,
                    liveGlobalScorePct = globalPct,
                    liveAdvice = if (advice.isBlank() && results.size == 1)
                        "校验完成：当前仅 1 个特征，暂无干扰分对比。" else advice.trim(),
                    liveAtMs = System.currentTimeMillis(),
                    liveStale = false,
                )
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            RunLog.w("Workbench", "预览校验匹配失败：${t.javaClass.simpleName}: ${t.message}")
        } finally {
            bmp.recycle()
        }
    }

    override fun onCleared() {
        liveJob?.cancel()
        unbindCaptureCallbacks()
        super.onCleared()
    }
}
