package dev.nymph.auto.ui.sceneworkbench

import android.graphics.Bitmap
import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nymph.auto.model.*
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Unified Scene Workbench.
 *
 * - Full-res artwork as background (never downsampled for logic).
 * - Feature boxes + numbered pointers always visible, multi-select, drag/resize/delete.
 * - Contextual inspector on the right / bottom.
 * - Explicit Action-binding mode.
 * - Live threshold feedback (heat / pass-fail) while slider drags.
 */
@Composable
fun SceneWorkbenchScreen(
    viewModel: SceneWorkbenchViewModel,
    onClose: () -> Unit = {},
    onSave: (SceneDocument) -> Unit = {}
) {
    val state by viewModel.state.collectAsState()
    val doc = state.document
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current

    // Scale factor: display size -> full-res artwork
    val scaleX = if (canvasSize.width > 0 && doc.canvasWidthPx > 0)
        doc.canvasWidthPx.toFloat() / canvasSize.width else 1f
    val scaleY = if (canvasSize.height > 0 && doc.canvasHeightPx > 0)
        doc.canvasHeightPx.toFloat() / canvasSize.height else 1f

    Column(Modifier.fillMaxSize().background(Color(0xFF0D0D12))) {
        // Top bar
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onClose) { Text("取消", color = Color(0xFF80CBC4)) }
            Spacer(Modifier.weight(1f))
            Text(
                "场景工作台",
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                fontSize = 18.sp
            )
            Spacer(Modifier.weight(1f))
            Button(
                onClick = { onSave(doc) },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF26A69A))
            ) { Text("保存") }
        }

        // Toolbar
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AssistChip(
                onClick = { /* re-capture via pipeline / FloatingEditorService */ },
                label = { Text("重新抓画布") }
            )
            AssistChip(
                onClick = {
                    // Add pointer at center of current view
                    val cx = doc.canvasWidthPx / 2f
                    val cy = doc.canvasHeightPx / 2f
                    viewModel.addPointer(cx, cy)
                },
                label = { Text("+ 拾取坐标") }
            )
            FilterChip(
                selected = state.actionBindingMode,
                onClick = { viewModel.setActionBindingMode(!state.actionBindingMode) },
                label = { Text(if (state.actionBindingMode) "绑定中…" else "动作绑定") }
            )
        }

        Row(Modifier.weight(1f).fillMaxWidth()) {
            // Canvas
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(Color.Black)
                    .onSizeChanged { canvasSize = it }
                    .pointerInput(doc, state.selectedPointerIds, state.selectedFeatureIds) {
                        detectTapGestures(
                            onTap = { offset ->
                                val ax = offset.x * scaleX
                                val ay = offset.y * scaleY
                                // Hit-test features first, then pointers
                                val hitFeature = doc.features.findLast { f ->
                                    val r = f.rect.toRectF()
                                    r.contains(ax, ay)
                                }
                                if (hitFeature != null) {
                                    viewModel.selectFeatures(setOf(hitFeature.id))
                                    return@detectTapGestures
                                }
                                val hitPointer = doc.pointers.findLast { p ->
                                    val dx = ax - p.x
                                    val dy = ay - p.y
                                    dx * dx + dy * dy <= (p.range.radiusPx * 2.5f).let { it * it }
                                }
                                if (hitPointer != null) {
                                    viewModel.selectPointers(setOf(hitPointer.id))
                                } else {
                                    viewModel.clearSelection()
                                }
                            },
                            onLongPress = { offset ->
                                val ax = offset.x * scaleX
                                val ay = offset.y * scaleY
                                viewModel.addPointer(ax, ay)
                            }
                        )
                    }
            ) {
                SceneCanvas(
                    document = doc,
                    selectedPointerIds = state.selectedPointerIds,
                    selectedFeatureIds = state.selectedFeatureIds,
                    liveMatches = state.liveMatches,
                    displayScaleX = 1f / scaleX,
                    displayScaleY = 1f / scaleY,
                    onPointerDrag = { id, nx, ny ->
                        viewModel.updatePointer(id) { it.copy(x = nx, y = ny) }
                    },
                    onFeatureDragResize = { id, rect ->
                        viewModel.moveResizeFeature(id, rect)
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }

            // Contextual inspector
            InspectorPanel(
                state = state,
                viewModel = viewModel,
                modifier = Modifier
                    .width(280.dp)
                    .fillMaxHeight()
                    .background(Color(0xFF16161E))
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp)
            )
        }

        // Bottom status
        Text(
            "原画 ${doc.canvasWidthPx}×${doc.canvasHeightPx} · " +
                "指针 ${doc.pointers.size} · 特征 ${doc.features.size} · " +
                if (state.isDirty) "未保存" else "已保存",
            color = Color(0xFF9E9E9E),
            fontSize = 12.sp,
            modifier = Modifier.padding(8.dp)
        )
    }
}

@Composable
private fun SceneCanvas(
    document: SceneDocument,
    selectedPointerIds: Set<String>,
    selectedFeatureIds: Set<String>,
    liveMatches: Map<String, LiveMatchSnapshot>,
    displayScaleX: Float,
    displayScaleY: Float,
    onPointerDrag: (String, Float, Float) -> Unit,
    onFeatureDragResize: (String, RectF) -> Unit,
    modifier: Modifier = Modifier
) {
    val bitmap = document.artworkBitmap
    var dragPointerId by remember { mutableStateOf<String?>(null) }
    var dragFeatureId by remember { mutableStateOf<String?>(null) }
    var dragMode by remember { mutableStateOf("move") } // move | resize-br

    Canvas(
        modifier = modifier.pointerInput(document, selectedPointerIds, selectedFeatureIds) {
            detectDragGestures(
                onDragStart = { offset ->
                    val ax = offset.x / displayScaleX
                    val ay = offset.y / displayScaleY
                    // Prefer selected items
                    val selP = document.pointers.firstOrNull { it.id in selectedPointerIds }
                    if (selP != null) {
                        val dx = ax - selP.x
                        val dy = ay - selP.y
                        if (dx * dx + dy * dy < (selP.range.radiusPx * 3f).let { it * it }) {
                            dragPointerId = selP.id
                            return@detectDragGestures
                        }
                    }
                    val selF = document.features.firstOrNull { it.id in selectedFeatureIds }
                    if (selF != null) {
                        val r = selF.rect.toRectF()
                        // Bottom-right handle
                        if (kotlin.math.abs(ax - r.right) < 40f && kotlin.math.abs(ay - r.bottom) < 40f) {
                            dragFeatureId = selF.id
                            dragMode = "resize-br"
                        } else if (r.contains(ax, ay)) {
                            dragFeatureId = selF.id
                            dragMode = "move"
                        }
                    }
                },
                onDrag = { change, dragAmount ->
                    change.consume()
                    val dax = dragAmount.x / displayScaleX
                    val day = dragAmount.y / displayScaleY
                    dragPointerId?.let { id ->
                        val p = document.pointers.find { it.id == id } ?: return@let
                        onPointerDrag(id, p.x + dax, p.y + day)
                    }
                    dragFeatureId?.let { id ->
                        val f = document.features.find { it.id == id } ?: return@let
                        val r = f.rect.toRectF()
                        val nr = when (dragMode) {
                            "resize-br" -> RectF(r.left, r.top, r.right + dax, r.bottom + day)
                            else -> RectF(r.left + dax, r.top + day, r.right + dax, r.bottom + day)
                        }
                        // Keep positive size
                        if (nr.width() > 8f && nr.height() > 8f) {
                            onFeatureDragResize(id, nr)
                        }
                    }
                },
                onDragEnd = {
                    dragPointerId = null
                    dragFeatureId = null
                },
                onDragCancel = {
                    dragPointerId = null
                    dragFeatureId = null
                }
            )
        }
    ) {
        // Background: full-res bitmap scaled to canvas
        if (bitmap != null && !bitmap.isRecycled) {
            drawImage(
                image = bitmap.asImageBitmap(),
                dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt())
            )
        } else {
            drawRect(Color(0xFF1A1A22))
        }

        // Feature boxes
        document.features.forEach { box ->
            val r = box.rect.toRectF()
            val left = r.left * displayScaleX
            val top = r.top * displayScaleY
            val w = r.width() * displayScaleX
            val h = r.height() * displayScaleY
            val selected = box.id in selectedFeatureIds
            val pass = liveMatches[box.id]?.pass
            val strokeColor = when {
                pass == true -> Color(0xFF66BB6A)
                pass == false -> Color(0xFFEF5350)
                selected -> Color(0xFFFFEE58)
                else -> Color(0xFF42A5F5)
            }
            drawRect(
                color = strokeColor.copy(alpha = 0.15f),
                topLeft = Offset(left, top),
                size = Size(w, h)
            )
            drawRect(
                color = strokeColor,
                topLeft = Offset(left, top),
                size = Size(w, h),
                style = Stroke(width = if (selected) 4f else 2.5f)
            )
            // Label + live score
            val score = liveMatches[box.id]?.score
            val label = buildString {
                append(box.label.ifEmpty { "特征" })
                if (score != null) append(" ${(score * 100).roundToInt()}%")
            }
            drawContext.canvas.nativeCanvas.apply {
                val paint = android.graphics.Paint().apply {
                    color = android.graphics.Color.WHITE
                    textSize = 28f
                    isAntiAlias = true
                    setShadowLayer(4f, 0f, 0f, android.graphics.Color.BLACK)
                }
                drawText(label, left + 6f, top + 30f, paint)
            }
            // Resize handle
            if (selected) {
                drawCircle(
                    color = Color.White,
                    radius = 10f,
                    center = Offset(left + w, top + h)
                )
            }
        }

        // Pointers ①②③…
        document.pointers.forEach { p ->
            val cx = p.x * displayScaleX
            val cy = p.y * displayScaleY
            val selected = p.id in selectedPointerIds
            val r = p.range.radiusPx * displayScaleX
            drawCircle(
                color = if (selected) Color(0xFF26A69A) else Color(0xFF00BCD4),
                radius = r,
                center = Offset(cx, cy),
                style = Stroke(width = if (selected) 4f else 2.5f)
            )
            drawCircle(
                color = Color.White.copy(alpha = 0.85f),
                radius = 18f,
                center = Offset(cx, cy)
            )
            // Circled number
            val label = when (p.index) {
                in 1..20 -> listOf("①","②","③","④","⑤","⑥","⑦","⑧","⑨","⑩",
                    "⑪","⑫","⑬","⑭","⑮","⑯","⑰","⑱","⑲","⑳")[p.index - 1]
                else -> p.index.toString()
            }
            drawContext.canvas.nativeCanvas.apply {
                val paint = android.graphics.Paint().apply {
                    color = android.graphics.Color.BLACK
                    textSize = 28f
                    textAlign = android.graphics.Paint.Align.CENTER
                    isAntiAlias = true
                    isFakeBoldText = true
                }
                drawText(label, cx, cy + 10f, paint)
            }
        }
    }
}

@Composable
private fun InspectorPanel(
    state: SceneWorkbenchState,
    viewModel: SceneWorkbenchViewModel,
    modifier: Modifier = Modifier
) {
    val doc = state.document
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("检查器", color = Color.White, fontWeight = FontWeight.Bold)

        // Match policy (global for scene)
        Text("触发门控", color = Color(0xFFB0BEC5), fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                MatchPolicyKind.ALL to "全部",
                MatchPolicyKind.ANY to "任一",
                MatchPolicyKind.AT_LEAST_K to "至少K"
            ).forEach { (kind, label) ->
                FilterChip(
                    selected = doc.matchPolicy.kind == kind,
                    onClick = {
                        viewModel.setMatchPolicy(doc.matchPolicy.copy(kind = kind))
                    },
                    label = { Text(label, fontSize = 12.sp) }
                )
            }
        }
        if (doc.matchPolicy.kind == MatchPolicyKind.AT_LEAST_K) {
            var kText by remember(doc.matchPolicy.k) { mutableStateOf(doc.matchPolicy.k.toString()) }
            OutlinedTextField(
                value = kText,
                onValueChange = {
                    kText = it
                    it.toIntOrNull()?.let { v ->
                        viewModel.setMatchPolicy(doc.matchPolicy.copy(k = v.coerceAtLeast(1)))
                    }
                },
                label = { Text("K") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Divider(color = Color(0xFF2A2A35))

        // Selected pointer(s)
        val selPointers = doc.pointers.filter { it.id in state.selectedPointerIds }
        if (selPointers.isNotEmpty()) {
            Text("指针 ${selPointers.joinToString { "①".let { _ -> it.index.toString() } }}", color = Color.White)
            selPointers.forEach { p ->
                Text("坐标 (${p.x.roundToInt()}, ${p.y.roundToInt()})", color = Color(0xFF90A4AE), fontSize = 12.sp)
                Text("点击范围 r=${p.range.radiusPx.roundToInt()}px", color = Color(0xFF90A4AE), fontSize = 12.sp)
                Slider(
                    value = p.range.radiusPx,
                    onValueChange = { viewModel.setPointerRange(p.id, p.range.copy(radiusPx = it)) },
                    valueRange = 8f..120f
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = p.fireMode == FireMode.SIMULTANEOUS,
                        onClick = { viewModel.setPointerFireMode(p.id, FireMode.SIMULTANEOUS) },
                        label = { Text("同时", fontSize = 12.sp) }
                    )
                    FilterChip(
                        selected = p.fireMode == FireMode.INDEPENDENT,
                        onClick = { viewModel.setPointerFireMode(p.id, FireMode.INDEPENDENT) },
                        label = { Text("独立", fontSize = 12.sp) }
                    )
                }
                Text("动作: ${p.actions.joinToString { it.type }}", color = Color(0xFF80CBC4), fontSize = 12.sp)
            }
            TextButton(onClick = { viewModel.deletePointers(state.selectedPointerIds) }) {
                Text("删除选中指针", color = Color(0xFFEF5350))
            }
        }

        // Selected feature(s)
        val selFeatures = doc.features.filter { it.id in state.selectedFeatureIds }
        if (selFeatures.isNotEmpty()) {
            Text("特征框 (${selFeatures.size})", color = Color.White)
            selFeatures.forEach { f ->
                Text(f.label.ifEmpty { f.id.take(8) }, color = Color(0xFF90A4AE), fontSize = 12.sp)
                Text("阈值 ${(f.threshold * 100).roundToInt()}%", color = Color(0xFF90A4AE), fontSize = 12.sp)
                val live = state.liveMatches[f.id]
                if (live != null) {
                    Text(
                        if (live.pass) "实时: 命中 ${(live.score * 100).roundToInt()}%"
                        else "实时: 未命中 ${(live.score * 100).roundToInt()}%",
                        color = if (live.pass) Color(0xFF66BB6A) else Color(0xFFEF5350),
                        fontSize = 13.sp
                    )
                }
                Slider(
                    value = f.threshold,
                    onValueChange = { viewModel.setFeatureThreshold(f.id, it) },
                    valueRange = 0.1f..0.99f
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(
                        AiDescriptorKind.POINT to "点",
                        AiDescriptorKind.LINE to "线",
                        AiDescriptorKind.PLANE to "面"
                    ).forEach { (kind, label) ->
                        FilterChip(
                            selected = f.aiDescriptor.kind == kind,
                            onClick = { viewModel.setFeatureAiKind(f.id, kind) },
                            label = { Text(label, fontSize = 11.sp) }
                        )
                    }
                }
                // Auxiliary signals (explicitly secondary)
                Text("辅助信号 (非主路径)", color = Color(0xFF616161), fontSize = 11.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilterChip(
                        selected = f.aiDescriptor.kind == AiDescriptorKind.AUX_TEMPLATE,
                        onClick = { viewModel.setFeatureAiKind(f.id, AiDescriptorKind.AUX_TEMPLATE) },
                        label = { Text("模板", fontSize = 11.sp) }
                    )
                    FilterChip(
                        selected = f.aiDescriptor.kind == AiDescriptorKind.AUX_OCR,
                        onClick = { viewModel.setFeatureAiKind(f.id, AiDescriptorKind.AUX_OCR) },
                        label = { Text("OCR", fontSize = 11.sp) }
                    )
                }
            }
            TextButton(onClick = { viewModel.deleteFeatures(state.selectedFeatureIds) }) {
                Text("删除选中特征", color = Color(0xFFEF5350))
            }
        }

        if (selPointers.isEmpty() && selFeatures.isEmpty()) {
            Text(
                "点选画布上的指针或特征框进行编辑。\n长按画布添加指针。\n拖动阈值滑条可实时看到命中反馈。",
                color = Color(0xFF78909C),
                fontSize = 13.sp
            )
            Button(
                onClick = {
                    val w = doc.canvasWidthPx * 0.25f
                    val h = doc.canvasHeightPx * 0.12f
                    val cx = doc.canvasWidthPx / 2f
                    val cy = doc.canvasHeightPx / 2f
                    viewModel.addFeatureBox(RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2))
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF37474F))
            ) { Text("添加特征框") }
        }
    }
}
