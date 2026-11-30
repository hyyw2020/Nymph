// SPDX-License-Identifier: MIT
package dev.nymph.auto.ui.sceneworkbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.nymph.auto.core.model.Script

/**
 * 工作台进程内交接缓冲（P1）。
 *
 * 为什么不走 Intent extras：脚本 `assets` 含整帧原画质 PNG Base64，体积可达 MB 级，
 * startActivity extras 经 Binder 传递（事务上限约 1MB），会触发
 * `TransactionTooLargeException`。MainActivity 与 SceneWorkbenchActivity 同进程，
 * 用单例缓冲零拷贝交接，生命周期与进程一致。
 *
 * 数据流（单向）：EditorScreen 写 [pendingScript] → Activity 读并置空 →
 * Activity 保存时写 [savedScript]（Compose State）→ EditorScreen 观察消费后置空。
 */
object WorkbenchSession {

    /** 编辑器 → 工作台：待编辑的完整脚本快照。Activity onCreate 消费后置空。 */
    @Volatile
    var pendingScript: Script? = null

    /** 工作台 → 编辑器：最近一次保存（含抓帧瞬间落盘）的完整脚本。消费后置 null。 */
    var savedScript by mutableStateOf<Script?>(null)
        private set

    /** 工作台保存（显式保存与静默落盘共用同一入口，杜绝两套逻辑漂移）。 */
    fun publishSaved(script: Script) {
        savedScript = script
    }

    /** 编辑器侧消费回传脚本（幂等，取走即清）。 */
    fun consumeSaved(): Script? {
        val s = savedScript ?: return null
        savedScript = null
        return s
    }

    /** 异常退出兜底：清空缓冲防串台。 */
    fun reset() {
        pendingScript = null
        savedScript = null
    }
}
