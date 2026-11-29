package dev.nymph.auto.engine

import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Collections
import java.util.IdentityHashMap

/**
 * 节点查找：不依赖截图的识别通道（全版本 Android 8+ 可用）。
 *
 * 能力对齐自动精灵「点击节点 / 出现节点 / 点击文字」：
 *  - id / class / text / depth 组合条件
 *  - 支持跨窗口（系统状态栏、悬浮窗、分屏、系统弹窗、输入法）—— flags 已配
 *    FLAG_RETRIEVE_INTERACTIVE_WINDOWS
 *  - 节点直接点击（被遮挡时也可点，对应自动精灵的"节点直接点击模式"）
 *
 * ## 节点生命周期（v3.2.3，借用语义）
 *
 * `rootInActiveWindow()` 与每次 `getChild()` 都返回**调用方拥有的** AccessibilityNodeInfo，
 * 不用必须 `recycle()` 归还给无障碍框架的对象池（API 26–32 是真实池化；33+ 为 no-op）。
 * 旧实现整条 DFS 从不回收：场景驱动每帧拉一棵树，长跑时 native peer 持续累积，
 * 大树界面（系统设置 / 游戏助手 / 多窗口）会表现为 RSS 缓升直至服务被系统杀。
 *
 * 本类统一三条纪律，禁止绕过：
 *  1. 入口一律 `withRoot { }`，根节点在 finally 回收；
 *  2. 子节点遍历一律 `forEachChild(node) { }`，子节点在每轮 finally 回收；
 *  3. 任何 `AccessibilityNodeInfo` 都不得逃出本类——对外只返回纯数据 [NodeHit]。
 *
 * 唯一例外是 [clickInTree] 里沿 parent 链上溯：每取到 next 后立刻释放当前节点。
 */
class NodeFinder {

    fun find(
        id: String,
        className: String,
        text: String,
        depthMin: Int,
        depthMax: Int,
    ): NodeHit? {
        val ids = id.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val classes = className.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val texts = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        return withRoot { root -> dfs(root, 0, ids, classes, texts, depthMin, depthMax) }
    }

    /** 按文本查找（"点击文字"的节点兜底通道，OCR 不可用时降级）。 */
    fun findByText(text: String, regex: Boolean): NodeHit? = withRoot { root ->
        if (regex) {
            // v2.9.35：正则模式必须直接用 re.matches 逐节点匹配，禁止用正则源串
            // 做字面 contains 预过滤（含 \d .* | 等元字符时恒不匹配）；编译失败
            // 显式返回 null，绝不降级为字面包含（静默切换语义无从排查）。
            val re = runCatching { Regex(text) }.getOrNull() ?: return@withRoot null
            dfs(root, 0, emptyList(), emptyList(), emptyList(), 0, 0, textRegex = re)
        } else {
            dfs(root, 0, emptyList(), emptyList(), listOf(text), 0, 0)
        }
    }

    private fun dfs(
        node: AccessibilityNodeInfo,
        depth: Int,
        ids: List<String>,
        classes: List<String>,
        texts: List<String>,
        depthMin: Int,
        depthMax: Int,
        textRegex: Regex? = null,
    ): NodeHit? {
        val viewId = node.viewIdResourceName.orEmpty()
        val cls = node.className?.toString().orEmpty()
        val txt = node.text?.toString() ?: node.contentDescription?.toString().orEmpty()
        val inDepth = (depthMin == 0 || depth >= depthMin) && (depthMax == 0 || depth <= depthMax)
        val match = inDepth && when {
            ids.isNotEmpty() && ids.none { viewId.contains(it) } -> false
            classes.isNotEmpty() && classes.none { cls.contains(it) } -> false
            textRegex != null -> textRegex.matches(txt)
            texts.isNotEmpty() && texts.none { txt.contains(it) } -> false
            ids.isEmpty() && classes.isEmpty() && texts.isEmpty() -> false
            else -> true
        }
        if (match) {
            val (cx, cy) = node.centerInScreen()
            return NodeHit(cx, cy, txt, viewId, cls, depth)
        }
        var found: NodeHit? = null
        forEachChild(node) { child ->
            found = dfs(child, depth + 1, ids, classes, texts, depthMin, depthMax, textRegex)
            found != null
        }
        return found
    }

    /** 点击节点（优先 ACTION_CLICK；被遮挡时退回强制坐标点击）。 */
    fun click(hit: NodeHit, direct: Boolean): Boolean =
        withRoot { root -> clickInTree(root, hit, direct) } ?: false

    private fun clickInTree(
        node: AccessibilityNodeInfo,
        hit: NodeHit,
        direct: Boolean,
    ): Boolean {
        if (matches(node, hit)) {
            if (direct) return false
            if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            // parent 链：每层都是独立实例，取到 next 后立刻归还当前层。
            var p = runCatching { node.parent }.getOrNull()
            while (p != null) {
                val cur = p
                p = runCatching { cur.parent }.getOrNull()
                val clicked = try {
                    cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } finally {
                    recycle(cur)
                }
                if (clicked) return true
            }
            return false
        }
        var clicked = false
        forEachChild(node) { child ->
            clicked = clickInTree(child, hit, direct)
            clicked
        }
        return clicked
    }

    private fun matches(node: AccessibilityNodeInfo, hit: NodeHit): Boolean =
        node.viewIdResourceName.orEmpty() == hit.viewId &&
            (node.text?.toString() ?: node.contentDescription?.toString().orEmpty()) == hit.text

    /** 向当前聚焦输入框写入文本（IME 不可用时的降级输入）。 */
    fun setText(text: String): Boolean = withRoot { root ->
        val focus = runCatching {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull() ?: return@withRoot false
        try {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            focus.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } finally {
            if (focus !== root) recycle(focus)
        }
    } ?: false

    // ------------------------------------------------------------ 命中预览（裁定阶段 1.5）

    /**
     * 命中预览（仅语义路径成立）："这一下会打在哪个节点"。
     *
     * 算法（对标 android-mouse-cursor 的 findSmallestNodeAtPoint）：
     * 窗口层级从顶往下，每个窗口内深度优先取**最小的、bounds 包含该点**的可交互节点。
     *
     * 两个平台坑：
     *  1. getWindows() 的 z-order 方向平台不保证——先试活动窗口根（通常是顶层
     *     交互窗口），再两种顺序各扫一遍，取第一个命中；
     *  2. Android 15 系统对话框的 boundsInScreen 可能超出屏幕——取值前按真实
     *     尺寸裁剪校验（越界窗口/节点直接跳过）。
     *
     * 像素路径（Unity/Flutter/游戏）拿不到预览：无可访问节点时返回 null，
     * 由调用方降级为"邻域放大 + 准星"，确认只能靠实注。
     */
    fun findSmallestNodeAt(x: Int, y: Int): NodeHit? {
        val service = AutoClickService.live() ?: return null
        val frame = service.frame() ?: return null
        val cx = x.coerceIn(0, frame.width - 1)
        val cy = y.coerceIn(0, frame.height - 1)
        // 多窗口根集合：用 identity 去重，避免同一实例被回收两次。
        val roots = Collections.newSetFromMap(
            IdentityHashMap<AccessibilityNodeInfo, Boolean>(),
        )
        runCatching { service.rootInActiveWindow() }.getOrNull()?.let { roots += it }
        runCatching { service.windows }.getOrNull()?.forEach { w ->
            runCatching { w.root }.getOrNull()?.let { roots += it }
        }
        if (roots.isEmpty()) return null
        val ordered = roots.toList()
        try {
            // 活动根 → 列表顺序 → 反序（覆盖两种 z-order 约定）
            for (pass in 0..1) {
                val seq = if (pass == 0) ordered else ordered.asReversed()
                for (root in seq) {
                    smallestAt(root, cx, cy, frame.width, frame.height)?.let { return it.first }
                }
            }
            return null
        } finally {
            ordered.forEach { recycle(it) }
        }
    }

    /** @return (命中节点, 面积) 或 null；同层取面积最小者。 */
    private fun smallestAt(
        node: AccessibilityNodeInfo,
        x: Int, y: Int, w: Int, h: Int,
    ): Pair<NodeHit, Long>? {
        val r = Rect().also { node.getBoundsInScreen(it) }
        // 裁剪校验：Android 15 系统对话框 bounds 可能超屏，按真实尺寸夹取
        val l = r.left.coerceAtLeast(0)
        val t = r.top.coerceAtLeast(0)
        val rr = r.right.coerceAtMost(w)
        val bb = r.bottom.coerceAtMost(h)
        if (l >= rr || t >= bb) return null        // 与屏幕无有效交集
        if (x < l || x >= rr || y < t || y >= bb) return null // 不含该点
        val area = (rr - l).toLong() * (bb - t).toLong()
        var best: Pair<NodeHit, Long>? = null
        if (isInteractive(node)) {
            val (cx, cy) = node.centerInScreen()
            best = NodeHit(
                cx, cy,
                node.text?.toString() ?: node.contentDescription?.toString().orEmpty(),
                node.viewIdResourceName.orEmpty(),
                node.className?.toString().orEmpty(),
                0,
            ) to area
        }
        forEachChild(node) { child ->
            val cand = smallestAt(child, x, y, w, h)
            if (cand != null && (best == null || cand.second < best!!.second)) best = cand
            false
        }
        return best
    }

    private fun isInteractive(node: AccessibilityNodeInfo): Boolean =
        node.isClickable || node.isLongClickable || node.isEditable ||
            !node.text.isNullOrEmpty() || !node.contentDescription.isNullOrEmpty()

    // ------------------------------------------------------------ 敏感页探测（裁定补充项）

    /**
     * accessibilityDataSensitive 探测（Android 13+ 标记、16+ 严格执行）：
     * 开发者标记敏感视图后，未声明 isAccessibilityTool 的无障碍服务读不到
     * 该节点内容、也无法模拟操作——语义吸附、命中预览、后置断言在这类页面
     * 全部不可用，必须作为一等状态检测并提示（裁定补充项）。
     *
     * @return 当前窗口树中标记为敏感的节点数（0=非敏感页）
     */
    fun countSensitiveNodes(): Int {
        // v2.9.24：isAccessibilityDataSensitive() 自 API 34（Android 14）起才公开。
        // 旧门限写成 33，导致 Android 13 设备对**每个节点**都触发一次
        // NoSuchMethodError（被 runCatching 吞掉，但异常构造本身很贵），
        // 大节点树页面上探测耗时可放大数倍；这里按真实 API 级别设门限。
        if (Build.VERSION.SDK_INT < 34) return 0
        val counted = withRoot { root ->
            var count = 0
            fun walk(n: AccessibilityNodeInfo) {
                // 保留 runCatching：个别 OEM 会在自家 ROM 上裁剪/替换该实现。
                val sensitive = runCatching { n.isAccessibilityDataSensitive }.getOrDefault(false)
                if (sensitive) count++
                forEachChild(n) { child ->
                    walk(child)
                    false
                }
            }
            walk(root)
            count
        }
        return counted ?: 0
    }

    // ------------------------------------------------------------ 生命周期工具

    /** 持有一个根节点并在出口归还；`block` 内不得把节点带出（对外只给 NodeHit）。 */
    private inline fun <T> withRoot(block: (AccessibilityNodeInfo) -> T?): T? {
        val root = runCatching {
            AutoClickService.live()?.rootInActiveWindow()
        }.getOrNull() ?: return null
        return try {
            block(root)
        } finally {
            recycle(root)
        }
    }

    /** 唯一允许出现 `getChild` 的地方：子节点在每轮 finally 归还。返回 true 表示停止遍历。 */
    private inline fun forEachChild(
        node: AccessibilityNodeInfo,
        block: (AccessibilityNodeInfo) -> Boolean,
    ) {
        val count = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until count) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            val stop = try {
                block(child)
            } finally {
                recycle(child)
            }
            if (stop) return
        }
    }

    /** API 26–32 归还对象池；33+ 为 no-op。任何回收异常都不得影响脚本流程。 */
    @Suppress("DEPRECATION")
    private fun recycle(node: AccessibilityNodeInfo?) {
        if (node == null) return
        runCatching { node.recycle() }
    }
}
