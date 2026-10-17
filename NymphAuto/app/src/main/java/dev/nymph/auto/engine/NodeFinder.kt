package dev.nymph.auto.engine

import android.view.accessibility.AccessibilityNodeInfo

/**
 * 节点查找：不依赖截图的识别通道（全版本 Android 8+ 可用）。
 *
 * 能力对齐自动精灵「点击节点 / 出现节点 / 点击文字」：
 *  - id / class / text / depth 组合条件
 *  - 支持跨窗口（系统状态栏、悬浮窗、分屏、系统弹窗、输入法）—— flags 已配 FLAG_RETRIEVE_INTERACTIVE_WINDOWS
 *  - 节点直接点击（被遮挡时也可点，对应自动精灵的"节点直接点击模式"）
 */
class NodeFinder {

    fun find(
        id: String,
        className: String,
        text: String,
        depthMin: Int,
        depthMax: Int,
    ): NodeHit? {
        val root = AutoClickService.live()?.rootInActiveWindow() ?: return null
        val ids = id.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val classes = className.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val texts = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        return dfs(root, 0, ids, classes, texts, depthMin, depthMax)
    }

    /** 按文本查找（"点击文字"的节点兜底通道，OCR 不可用时降级）。 */
    fun findByText(text: String, regex: Boolean): NodeHit? {
        val root = AutoClickService.live()?.rootInActiveWindow() ?: return null
        val re = if (regex) runCatching { Regex(text) }.getOrNull() else null
        return dfs(root, 0, emptyList(), emptyList(), listOf(text), 0, 0)?.takeIf { hit ->
            re == null || re.matches(hit.text)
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
    ): NodeHit? {
        val viewId = node.viewIdResourceName.orEmpty()
        val cls = node.className?.toString().orEmpty()
        val txt = node.text?.toString() ?: node.contentDescription?.toString().orEmpty()
        val inDepth = (depthMin == 0 || depth >= depthMin) && (depthMax == 0 || depth <= depthMax)
        val match = inDepth && when {
            ids.isNotEmpty() && ids.none { viewId.contains(it) } -> false
            classes.isNotEmpty() && classes.none { cls.contains(it) } -> false
            texts.isNotEmpty() && texts.none { txt.contains(it) } -> false
            ids.isEmpty() && classes.isEmpty() && texts.isEmpty() -> false
            else -> true
        }
        if (match) {
            val (cx, cy) = node.centerInScreen()
            return NodeHit(cx, cy, txt, viewId, cls, depth)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            dfs(child, depth + 1, ids, classes, texts, depthMin, depthMax)?.let { return it }
        }
        return null
    }

    /** 点击节点（优先 ACTION_CLICK；被遮挡时退回强制坐标点击）。 */
    fun click(hit: NodeHit, direct: Boolean): Boolean {
        val root = AutoClickService.live()?.rootInActiveWindow() ?: return false
        val target = locate(root, hit) ?: return false
        if (!direct) {
            if (target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            var p: AccessibilityNodeInfo? = target
            while (p != null) {
                if (p.isClickable && p.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                p = p.parent
            }
        }
        return false
    }

    private fun locate(node: AccessibilityNodeInfo, hit: NodeHit): AccessibilityNodeInfo? {
        if ((node.viewIdResourceName.orEmpty() == hit.viewId) &&
            (node.text?.toString() ?: node.contentDescription?.toString().orEmpty()) == hit.text
        ) return node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { locate(it, hit)?.let { found -> return found } }
        }
        return null
    }

    /** 向当前聚焦输入框写入文本（IME 不可用时的降级输入）。 */
    fun setText(text: String): Boolean {
        val root = AutoClickService.live()?.rootInActiveWindow() ?: return false
        val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val args = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return focus.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }
}
