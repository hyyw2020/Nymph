// SPDX-License-Identifier: MIT
package dev.nymph.auto.ui.sceneworkbench

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.nymph.auto.core.design.SceneBoard
import dev.nymph.auto.core.design.SceneCanvas
import dev.nymph.auto.core.design.SceneCanvas.CanvasPoint
import dev.nymph.auto.core.design.SceneCanvas.PointGesture
import dev.nymph.auto.core.model.Combine
import dev.nymph.auto.core.model.GlobalVerifyMethod
import dev.nymph.auto.core.model.Region
import dev.nymph.auto.ui.compose.sceneStatusColors
import kotlin.math.abs

/**
 * 场景工作台（#1～#6 迁移版）。数据真源为 core `SceneCanvas`，全部业务在
 * `SceneWorkbenchViewModel`；本文件只做渲染与手势分发。
 *
 * 已裁决的交互改动：
 * - #1：抓帧触发器是页面内顶栏常驻按钮（与方向无关），不再依赖相机球悬浮窗。
 * - #2：全部颜色绑定语义 token（MaterialTheme.colorScheme / sceneStatusColors），
 *   状态必须同时有文字 / 数值 / 线型承载，颜色只作冗余编码。
 * - #3：`points` 为空且无底图 → 零 marker 零热区；旧脚本（有底图无 points）显示
 *   带编号「旧」的兼容落点，绝不接受无编号圆点。
 * - #4：clickZone（蓝框搜索区）UI 与编辑入口整体删除，字段由数据层原样透传。
 * - #6：方向绑定 UI 与写入路径删除，保存时由 WorkbenchSaver 归一为 ANY。
 * - #7：阈值旁显示「预览校验 · 算法 · 当前分/阈值 · ✓/✕」，stale 分数明示。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SceneWorkbenchScreen(
    viewModel: SceneWorkbenchViewModel,
    onClose: () -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val bgBitmap by viewModel.bgBitmap.collectAsState()
    val status = sceneStatusColors()

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("场景工作台") },
            navigationIcon = {
                // 返回即保存：与旧版「返回前先静默落盘」语义一致，用户直接返回不丢场景。
                IconButton(onClick = {
                    viewModel.persist(auto = true)
                    onClose()
                }) {
                    Icon(Icons.Filled.Close, contentDescription = "返回并保存")
                }
            },
            actions = {
                // #1：抓帧按钮页面内常驻，横竖屏均可见可操作；状态文字明示抓帧中。
                Button(
                    onClick = { viewModel.grabFrame() },
                    enabled = !state.grabbing,
                ) {
                    Text(
                        if (state.grabbing) "抓帧中…"
                        else if (state.canvas.hasBackground()) "重新抓画布"
                        else "抓取当前画面"
                    )
                }
            },
        )

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "抓一张当前画面作底图，然后在图上拾取点击坐标、框住要识别的元素。画面会自动保存，可随时回来继续编辑。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )

            // 同屏三态切换：拾取坐标 / 框特征 / 整图校验
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = state.tab == 0, onClick = { viewModel.setTab(0) }, label = { Text("拾取坐标") })
                FilterChip(selected = state.tab == 1, onClick = { viewModel.setTab(1) }, label = { Text("框特征") })
                FilterChip(selected = state.tab == 2, onClick = { viewModel.setTab(2) }, label = { Text("整图校验") })
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.tab == 1) {
                    TextButton(onClick = { viewModel.addFeature() }, enabled = state.canvas.hasBackground()) {
                        Text("+ 加特征框")
                    }
                }
                if (state.tab == 0) {
                    TextButton(onClick = { viewModel.addPoint() }, enabled = state.canvas.hasBackground()) {
                        Text("+ 拾取坐标")
                    }
                }
            }

            val bmp = bgBitmap
            if (bmp != null) {
                WorkbenchCanvasBoard(
                    bitmap = bmp,
                    canvas = state.canvas,
                    liveResults = state.liveResults,
                    liveStale = state.liveStale,
                    selectedFeature = state.selectedFeature,
                    selectedPoint = state.selectedPoint,
                    onSelectFeature = viewModel::selectFeature,
                    onSelectPoint = viewModel::selectPoint,
                    onFeatureRect = viewModel::updateFeatureRect,
                    onFeatureTemplate = { index, rect ->
                        viewModel.applyFeatureTemplate(index, rect)
                    },
                    onPointMove = { index, x, y ->
                        if (index in state.canvas.points.indices) {
                            // 按索引更新点位归一化坐标 + 原画像素真源（v3.1.4 拖拽修复口径）。
                            viewModel.updatePoint(index) { it.copy(x = x, y = y) }
                            val px = if (state.canvas.widthPx > 0) (x / 100.0 * state.canvas.widthPx).toInt() else -1
                            val py = if (state.canvas.heightPx > 0) (y / 100.0 * state.canvas.heightPx).toInt() else -1
                            viewModel.updatePoint(index) { it.copy(xPx = px, yPx = py) }
                        } else {
                            // 旧脚本单落点兼容分支（points 为空、有底图）。
                            viewModel.updateLegacyPoint(x, y)
                        }
                    },
                )
            } else {
                // #3：无底图 → 纯占位提示，零 marker 零拖拽热区零兼容落点圆环。
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(180.dp)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (state.grabbing) "抓取中…" else "尚无画布，点顶部「抓取当前画面」",
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }

            // ── 框特征态（tab==1）
            if (state.tab == 1) {
                FeaturePanel(state, viewModel)
            }

            // ── 拾取坐标态（tab==0）
            if (state.tab == 0) {
                PointPanel(state, viewModel)
            }

            // ── 整图门态（tab==2）
            if (state.tab == 2) {
                GlobalVerifyPanel(state, viewModel)
            }

            if (state.message.isNotBlank()) {
                Text(state.message, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface)
            }

            // 保存门槛提示：明确告知还差什么。
            if (!state.canSave && state.canvas.hasBackground()) {
                val missing = buildList {
                    if (state.canvas.points.isEmpty()) add("拾取至少一个点击坐标")
                    if (state.canvas.features.isEmpty()) add("框选至少一个识别特征")
                }
                if (missing.isNotEmpty()) {
                    Text(
                        "还差：${missing.joinToString("、")}即可保存",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }

        // 底部保存条：整图门配置一并写回 Script（经 WorkbenchSaver 唯一写入口）。
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(onClick = {
                viewModel.persist(auto = true)
                onClose()
            }) { Text("取消") }
            Button(
                enabled = state.canSave,
                onClick = { viewModel.persist(auto = false) },
            ) { Text("保存") }
        }
    }
}

// ---------------------------------------------------------------------------
// 画布本体：底图 + 可拖拽特征框 + 编号点位。所有几何以百分比运算，与显示尺寸解耦。
// ---------------------------------------------------------------------------
@Composable
private fun WorkbenchCanvasBoard(
    bitmap: Bitmap,
    canvas: SceneCanvas,
    liveResults: Map<String, ValidationResult>,
    liveStale: Boolean,
    selectedFeature: Int,
    selectedPoint: Int,
    onSelectFeature: (Int) -> Unit,
    onSelectPoint: (Int) -> Unit,
    onFeatureRect: (Int, Region) -> Unit,
    onFeatureTemplate: (Int, Region) -> Unit,
    onPointMove: (Int, Double, Double) -> Unit,
) {
    var boxW by remember { mutableFloatStateOf(1f) }
    var boxH by remember { mutableFloatStateOf(1f) }
    val density = LocalDensity.current
    val status = sceneStatusColors()
    val primaryColor = MaterialTheme.colorScheme.primary

    val latestPoints by rememberUpdatedState(canvas.points)
    val imgW = bitmap.width.coerceAtLeast(1)
    val imgH = bitmap.height.coerceAtLeast(1)

    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(imgW.toFloat() / imgH)
            .background(Color.Black)
            .onSizeChanged { boxW = it.width.toFloat(); boxH = it.height.toFloat() },
    ) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "场景画布底图",
            contentScale = ContentScale.FillWidth,
            modifier = Modifier.fillMaxWidth(),
        )

        // 特征框——拖拽整体平移、四角缩放（实时回填）；选中项高亮。
        canvas.features.forEachIndexed { i, f ->
            val live = liveResults[f.id]
            DraggableRect(
                region = f.region,
                boxW = boxW, boxH = boxH,
                // 语义色 + 文字/数值冗余编码（#2）：命中✓/未命中✕ + 分数，不只靠颜色。
                color = when {
                    live != null && live.passed -> status.success
                    live != null && !live.passed -> status.error
                    selectedFeature == i -> MaterialTheme.colorScheme.tertiary
                    else -> status.candidate
                },
                label = buildString {
                    append(f.label.ifBlank { "特征${i + 1}" })
                    append(if (f.templateKey.isNotBlank()) "·模板已裁" else "·未裁模板")
                    if (live != null) {
                        append(" ${live.algorithm} ${live.scorePct}%/${live.thresholdPct}% ")
                        append(if (liveStale) "⏳重算中" else if (live.passed) "✓" else "✕")
                    }
                },
                onDragStart = { onSelectFeature(i) },
                onDrag = { startRegion, dxPct, dyPct ->
                    onFeatureRect(i, startRegion.copy(
                        leftPct = (startRegion.leftPct + dxPct).coerceIn(0.0, 100.0),
                        rightPct = (startRegion.rightPct + dxPct).coerceIn(0.0, 100.0),
                        topPct = (startRegion.topPct + dyPct).coerceIn(0.0, 100.0),
                        bottomPct = (startRegion.bottomPct + dyPct).coerceIn(0.0, 100.0),
                    ))
                },
                onDragEnd = { endRegion -> onFeatureTemplate(i, endRegion) },
            )
        }

        // 编号落点（#3）：points 为空时不渲染任何 marker（含兼容圆环）。
        val hitHalfPx = with(density) { 22.dp.toPx() }.toInt()
        canvas.points.forEachIndexed { i, p ->
            val px = (p.x / 100.0 * boxW).toInt()
            val py = (p.y / 100.0 * boxH).toInt()
            val markerColor = if (selectedPoint == i) primaryColor else primaryColor.copy(alpha = 0.75f)
            Box(
                Modifier
                    .offset { IntOffset(px - hitHalfPx, py - hitHalfPx) }
                    .size(44.dp)
                    .pointerInput(p.id) {
                        // 手势起点百分比快照，累计 dragAmount 算绝对坐标（避免逐帧冻结旧基准）。
                        var startX = p.x
                        var startY = p.y
                        var accDx = 0f
                        var accDy = 0f
                        detectDragGestures(
                            onDragStart = {
                                latestPoints.getOrNull(i)?.let { fresh ->
                                    startX = fresh.x; startY = fresh.y
                                }
                                accDx = 0f; accDy = 0f
                                onSelectPoint(i)
                            },
                        ) { change, dragAmount ->
                            change.consume()
                            accDx += dragAmount.x
                            accDy += dragAmount.y
                            onPointMove(
                                i,
                                (startX + accDx / boxW * 100.0).coerceIn(0.0, 100.0),
                                (startY + accDy / boxH * 100.0).coerceIn(0.0, 100.0),
                            )
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(24.dp)
                        .border(2.dp, markerColor, RoundedCornerShape(50)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        SceneCanvas.circledOrdinal(p.displayOrdinal(i)),
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
        // 旧画布脚本（有底图、无 points）显示带编号「旧」的兼容落点，idx=-1 走宿主兼容分支；
        // 拖动即写 pointX/pointY（编译层老画布单 TAP 路径，行为与旧版一致）。
        if (canvas.points.isEmpty()) {
            val px = (canvas.pointX / 100.0 * boxW).toInt()
            val py = (canvas.pointY / 100.0 * boxH).toInt()
            Box(
                Modifier
                    .offset { IntOffset(px - hitHalfPx, py - hitHalfPx) }
                    .size(44.dp)
                    .pointerInput(Unit) {
                        var startX = canvas.pointX
                        var startY = canvas.pointY
                        var accDx = 0f
                        var accDy = 0f
                        detectDragGestures(
                            onDragStart = { accDx = 0f; accDy = 0f },
                        ) { change, dragAmount ->
                            change.consume()
                            accDx += dragAmount.x
                            accDy += dragAmount.y
                            onPointMove(
                                -1,
                                (startX + accDx / boxW * 100.0).coerceIn(0.0, 100.0),
                                (startY + accDy / boxH * 100.0).coerceIn(0.0, 100.0),
                            )
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(24.dp)
                        .border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(50)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("旧", color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 特征框：可拖拽、可四角缩放的百分比矩形（旧版 DraggableRect 迁移）。
// ---------------------------------------------------------------------------
@Composable
private fun DraggableRect(
    region: Region,
    boxW: Float,
    boxH: Float,
    color: Color,
    label: String = "",
    onDragStart: () -> Unit = {},
    onDrag: (start: Region, dxPct: Double, dyPct: Double) -> Unit,
    onDragEnd: (end: Region) -> Unit = {},
) {
    val density = LocalDensity.current
    val latestRegion by rememberUpdatedState(region)
    val l = (region.leftPct / 100.0 * boxW).toInt()
    val t = (region.topPct / 100.0 * boxH).toInt()
    val w = ((region.rightPct - region.leftPct) / 100.0 * boxW).toInt().coerceAtLeast(8)
    val h = ((region.bottomPct - region.topPct) / 100.0 * boxH).toInt().coerceAtLeast(8)
    val wDp = with(density) { w.toDp() }
    val hDp = with(density) { h.toDp() }
    // 四角命中半径 24dp；最小尺寸 8px 守卫防塌缩（旧版 resized 同口径）。
    val cornerHitPx = with(density) { 24.dp.toPx() }
    val minSizePx = 8
    Box(
        Modifier
            .offset { IntOffset(l, t) }
            .size(wDp, hDp)
            .border(2.dp, color)
            .pointerInput(Unit) {
                var start = latestRegion
                var accDx = 0f
                var accDy = 0f
                var corner = RectCorner.NONE
                detectDragGestures(
                    onDragStart = { startPos ->
                        start = latestRegion
                        accDx = 0f; accDy = 0f
                        corner = if (startPos.x <= cornerHitPx || startPos.x >= size.width - cornerHitPx) {
                            if (startPos.y <= cornerHitPx) RectCorner.TL
                            else if (startPos.y >= size.height - cornerHitPx) RectCorner.BL
                            else RectCorner.NONE
                        } else if (startPos.y <= cornerHitPx || startPos.y >= size.height - cornerHitPx) {
                            if (startPos.x >= size.width - cornerHitPx) RectCorner.TR
                            else if (startPos.x <= cornerHitPx) RectCorner.TL
                            else RectCorner.NONE
                        } else RectCorner.NONE
                        onDragStart()
                    },
                    onDragEnd = {
                        val dx = accDx / boxW * 100.0
                        val dy = accDy / boxH * 100.0
                        val end = when (corner) {
                            RectCorner.NONE -> start.copy(
                                leftPct = (start.leftPct + dx).coerceIn(0.0, 100.0),
                                rightPct = (start.rightPct + dx).coerceIn(0.0, 100.0),
                                topPct = (start.topPct + dy).coerceIn(0.0, 100.0),
                                bottomPct = (start.bottomPct + dy).coerceIn(0.0, 100.0),
                            )
                            else -> resized(start, corner, dx, dy, boxW, boxH, minSizePx)
                        }
                        onDragEnd(end)
                    },
                ) { change, dragAmount ->
                    change.consume()
                    accDx += dragAmount.x
                    accDy += dragAmount.y
                    if (corner == RectCorner.NONE) {
                        // 拖拽实时回填（#4 门禁要求）：非仅在 onDragEnd 提交。
                        onDrag(start, accDx / boxW * 100.0, accDy / boxH * 100.0)
                    } else {
                        // 缩放也实时回填：按累计位移换算百分比，保持对边间距 ≥ 最小尺寸。
                        val dxPct = accDx / boxW * 100.0
                        val dyPct = accDy / boxH * 100.0
                        onDrag(resized(start, corner, dxPct, dyPct, boxW, boxH, minSizePx), 0.0, 0.0)
                    }
                }
            },
    ) {
        if (label.isNotBlank()) {
            Text(
                label,
                color = color,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier
                    .background(Color.Black.copy(alpha = 0.5f))
                    .padding(2.dp),
            )
        }
    }
}

/** 缩放手势命中的角。NONE = 整体平移。 */
private enum class RectCorner { NONE, TL, TR, BL, BR }

/**
 * 四角缩放：只改命中角，另两角固定；最小尺寸守卫防塌缩到一条线（#4 门禁）。
 * 位移先由 px 换算回百分比，再钳到 [0,100] 且保证对边间距不小于最小尺寸。
 */
private fun resized(
    start: Region,
    corner: RectCorner,
    dxPct: Double,
    dyPct: Double,
    boxW: Float,
    boxH: Float,
    minSizePx: Int,
): Region {
    val minWPct = minSizePx / boxW * 100.0
    val minHPct = minSizePx / boxH * 100.0
    var l = start.leftPct; var r = start.rightPct
    var t = start.topPct; var b = start.bottomPct
    when (corner) {
        RectCorner.TL -> {
            l = (start.leftPct + dxPct).coerceIn(0.0, (start.rightPct - minWPct).coerceAtLeast(0.0))
            t = (start.topPct + dyPct).coerceIn(0.0, (start.bottomPct - minHPct).coerceAtLeast(0.0))
        }
        RectCorner.TR -> {
            r = (start.rightPct + dxPct).coerceIn((start.leftPct + minWPct).coerceAtMost(100.0), 100.0)
            t = (start.topPct + dyPct).coerceIn(0.0, (start.bottomPct - minHPct).coerceAtLeast(0.0))
        }
        RectCorner.BL -> {
            l = (start.leftPct + dxPct).coerceIn(0.0, (start.rightPct - minWPct).coerceAtLeast(0.0))
            b = (start.bottomPct + dyPct).coerceIn((start.topPct + minHPct).coerceAtMost(100.0), 100.0)
        }
        RectCorner.BR -> {
            r = (start.rightPct + dxPct).coerceIn((start.leftPct + minWPct).coerceAtMost(100.0), 100.0)
            b = (start.bottomPct + dyPct).coerceIn((start.topPct + minHPct).coerceAtMost(100.0), 100.0)
        }
        RectCorner.NONE -> Unit
    }
    return start.copy(leftPct = l, rightPct = r, topPct = t, bottomPct = b)
}

// ---------------------------------------------------------------------------
// 框特征面板（tab==1）：实时（预览）校验开关 + 特征列表 + 组合/分组编排。
// ---------------------------------------------------------------------------
@Composable
private fun FeaturePanel(
    state: SceneWorkbenchUiState,
    viewModel: SceneWorkbenchViewModel,
) {
    val status = sceneStatusColors()
    Text("触发门控 · 框特征（1 个或多个）", fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurface)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Switch(checked = state.liveEnabled, onCheckedChange = { viewModel.setLiveEnabled(it) })
        Text("实时校验（预览校验 · 拖阈值当场见生效）", style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface)
    }
    if (state.liveEnabled) {
        val staleSuffix = if (state.liveStale) " · 分数已过期，重算中…" else ""
        Text(
            "预览校验（非运行期结果）$staleSuffix",
            style = MaterialTheme.typography.labelSmall,
            color = if (state.liveStale) status.warning else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (state.liveEnabled && state.liveAdvice.isNotBlank()) {
        Text(state.liveAdvice, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary)
    }
    if (state.canvas.features.isEmpty()) {
        Text("尚未框特征。点上方「+ 加特征框」，在底图上拖出稳定元素。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface)
    }
    state.canvas.features.forEachIndexed { i, f ->
        Column(
            Modifier
                .fillMaxWidth()
                .border(
                    1.dp,
                    if (state.selectedFeature == i) MaterialTheme.colorScheme.tertiary else Color.Transparent,
                )
                .padding(6.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = state.selectedFeature == i,
                    onClick = { viewModel.selectFeature(i) },
                    label = { Text(f.label.ifBlank { "特征${i + 1}" } + if (i == 0) " · 锁点锚" else "") },
                )
                Text(if (f.templateKey.isNotBlank()) "模板已裁" else "未裁模板",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { viewModel.removeFeature(i) }) { Text("删") }
            }
            val live = state.liveResults[f.id]
            Text(
                buildString {
                    append("相似度 ${f.similarity}%（${SceneBoard.combineLabel(state.canvas.combine)}）")
                    if (live != null) {
                        append(" · 预览 ${live.algorithm} ${live.scorePct}% / 阈值 ${live.thresholdPct}% ")
                        append(if (state.liveStale) "⏳重算中" else if (live.passed) "✓生效中" else "✗未达")
                    }
                },
                style = MaterialTheme.typography.labelSmall,
                color = when {
                    live == null -> MaterialTheme.colorScheme.onSurfaceVariant
                    state.liveStale -> status.warning
                    live.passed -> status.success
                    else -> status.error
                },
            )
            Slider(
                value = f.similarity.toFloat(),
                valueRange = SceneBoard.MIN_SIMILARITY.toFloat()..SceneBoard.MAX_SIMILARITY.toFloat(),
                onValueChange = { viewModel.updateFeatureSim(i, it.toInt()) },
            )
        }
    }
    if (state.canvas.features.size > 1) {
        Text("组合（m 特征同帧合取一次求值）", style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Combine.entries.forEach { cb ->
                FilterChip(
                    selected = state.canvas.combine == cb,
                    onClick = { viewModel.setOuterCombine(cb) },
                    label = { Text(SceneBoard.combineLabel(cb)) },
                )
            }
        }
        if (state.canvas.combine == Combine.N) {
            OutlinedTextField(
                value = state.canvas.minCount.coerceAtLeast(1).toString(),
                onValueChange = { s ->
                    val n = s.toIntOrNull()?.coerceIn(1, state.canvas.features.size) ?: 1
                    viewModel.setMinCount(n)
                },
                label = { Text("至少满足几个（N-of-M）") }, singleLine = true,
            )
        }
        HorizontalDivider(Modifier.padding(vertical = 6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = state.nestedEnabled, onCheckedChange = { viewModel.setNestedEnabled(it) })
            Text("分组组合（支持先分组再组合）", style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface)
        }
        if (state.nestedEnabled) {
            val cut = state.splitAt.coerceIn(1, state.canvas.features.size - 1)
            Text("前 $cut 个为第一组，其余为第二组", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Slider(
                value = cut.toFloat(),
                valueRange = 1f..(state.canvas.features.size - 1).toFloat(),
                steps = (state.canvas.features.size - 2).coerceAtLeast(0),
                onValueChange = { viewModel.setSplitAt(it.toInt()) },
            )
            Text("第一组内：", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Combine.entries.forEach { cb ->
                    FilterChip(selected = state.groupACombine == cb,
                        onClick = { viewModel.setGroupCombine(true, cb) },
                        label = { Text(SceneBoard.combineLabel(cb)) })
                }
            }
            Text("第二组内：", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Combine.entries.forEach { cb ->
                    FilterChip(selected = state.groupBCombine == cb,
                        onClick = { viewModel.setGroupCombine(false, cb) },
                        label = { Text(SceneBoard.combineLabel(cb)) })
                }
            }
            Text("两组之间按上方「组合」方式合并。任一组含未裁模板的特征时不触发。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(
            "运行时先校验画面和特征，都匹配了才会按坐标点击；只要有一项对不上就不会动作。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

// ---------------------------------------------------------------------------
// 拾取坐标面板（tab==0）：逐点手势 / 参数 / 执行关系。
// ---------------------------------------------------------------------------
@Composable
private fun PointPanel(
    state: SceneWorkbenchUiState,
    viewModel: SceneWorkbenchViewModel,
) {
    Text("点击坐标（${state.canvas.points.size}）· 按编号顺序执行",
        fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
    if (state.canvas.points.isEmpty()) {
        Text(
            if (state.canvas.hasBackground())
                "尚未拾取坐标。点上方「拾取坐标」后，在画布上拖动编号圆点定位。" +
                    "旧版脚本的单落点在画布上以「旧」标记显示，可直接拖动。"
            else "请先抓取画布底图。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
    state.canvas.points.forEachIndexed { i, p ->
        Column(
            Modifier
                .fillMaxWidth()
                .border(
                    1.dp,
                    if (state.selectedPoint == i) MaterialTheme.colorScheme.primary else Color.Transparent,
                )
                .padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = state.selectedPoint == i,
                    onClick = { viewModel.selectPoint(i) },
                    label = { Text(p.label.ifBlank { SceneCanvas.circledOrdinal(p.displayOrdinal(i)) }) },
                )
                Text("(${fmt(p.x)}, ${fmt(p.y)})%", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = {
                    viewModel.updatePoint(i) { it.copy(useAbsolute = !it.useAbsolute) }
                }) {
                    Text(if (p.useAbsolute) "绝对兜底" else "锚定相对")
                }
                TextButton(onClick = { viewModel.removePoint(i) }) { Text("删") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                PointGesture.entries.forEach { g ->
                    FilterChip(
                        selected = p.gesture == g,
                        onClick = { viewModel.updatePoint(i) { it.copy(gesture = g) } },
                        label = { Text(gestureLabel(g)) },
                    )
                }
            }
            Text("间隔 ${p.waitMs}ms", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Slider(
                value = p.waitMs.coerceAtMost(2000).toFloat(),
                valueRange = 0f..2000f,
                onValueChange = { ms -> viewModel.updatePoint(i) { it.copy(waitMs = ms.toLong()) } },
            )
            Text(
                "点击范围 ${p.touchRadiusPx}px${if (p.touchRadiusPx == 0) "（精确点）" else "（半径内随机）"}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Slider(
                value = p.touchRadiusPx.coerceAtMost(40).toFloat(),
                valueRange = 0f..40f,
                onValueChange = { r -> viewModel.updatePoint(i) { it.copy(touchRadiusPx = r.toInt()) } },
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = p.startAfter == -2,
                    onCheckedChange = { on ->
                        viewModel.updatePoint(i) { it.copy(startAfter = if (on) -2 else -1) }
                    },
                )
                Text("与同组点位同时执行", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface)
            }
            if (p.gesture == PointGesture.SWIPE) {
                Text("滑动终点 (${fmt(p.x2)}, ${fmt(p.y2)})% · 在画布上拖动另设",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    Text(
        "执行顺序：按编号依次点击，每步之间等待设定的间隔。",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

// ---------------------------------------------------------------------------
// 整图门面板（tab==2）：开关 + 阈值 + 预览 NCC 实测值（#7）。
// ---------------------------------------------------------------------------
@Composable
private fun GlobalVerifyPanel(
    state: SceneWorkbenchUiState,
    viewModel: SceneWorkbenchViewModel,
) {
    val status = sceneStatusColors()
    Text("整图基线校验（NCC）", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
    Text(
        "以当前画布作参照，画面不一致时不会动作。仅在相同界面、相同方向下有效。",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurface,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(
            selected = state.globalMethod == GlobalVerifyMethod.NCC,
            onClick = { viewModel.setGlobalMethod(GlobalVerifyMethod.NCC) },
            label = { Text("开（NCC）") },
        )
        FilterChip(
            selected = state.globalMethod == GlobalVerifyMethod.OFF,
            onClick = { viewModel.setGlobalMethod(GlobalVerifyMethod.OFF) },
            label = { Text("关（OFF）") },
        )
    }
    Text("阈值 ${state.globalSimilarity}%（保守初值 ${dev.nymph.auto.core.model.Script.DEFAULT_GLOBAL_VERIFY_SIMILARITY}）",
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Slider(
        value = state.globalSimilarity.toFloat(),
        valueRange = 1f..100f,
        onValueChange = { viewModel.setGlobalSimilarity(it.toInt()) },
    )
    // #7：整图门预览校验实测值 + stale 语义（颜色只是冗余编码，数值/文字为主）。
    if (state.liveEnabled && state.globalMethod == GlobalVerifyMethod.NCC) {
        val g = state.liveGlobalScorePct
        val passed = g != null && g >= state.globalSimilarity
        Text(
            buildString {
                append("预览校验 · 整图 NCC ")
                if (g == null) append("待测帧") else append("实测 ${g}% / 阈值 ${state.globalSimilarity}% ")
                if (g != null) append(if (state.liveStale) "⏳重算中" else if (passed) "✓" else "✕")
            },
            style = MaterialTheme.typography.labelSmall,
            color = when {
                g == null -> MaterialTheme.colorScheme.onSurfaceVariant
                state.liveStale -> status.warning
                passed -> status.success
                else -> status.error
            },
        )
    }
    Text(
        "阈值越高越严格：画面稍有不同就不会动作。建议先用默认值试跑，再按实际效果调整。",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

/** 点位手势的中文短标签（UI 直接渲染）。 */
private fun gestureLabel(g: PointGesture): String = when (g) {
    PointGesture.TAP -> "轻击"
    PointGesture.MULTI_TAP -> "双击"
    PointGesture.LONG_PRESS -> "长按"
    PointGesture.SWIPE -> "滑动"
}

/** 百分比坐标短格式（UI 直接渲染）。 */
private fun fmt(v: Double): String =
    if (v == v.toLong().toDouble()) v.toLong().toString() else String.format("%.1f", v)
