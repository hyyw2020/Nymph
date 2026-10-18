package dev.nymph.auto.core.store

import dev.nymph.auto.core.importer.ScriptCodec
import dev.nymph.auto.core.model.Action
import dev.nymph.auto.core.model.ActionType
import dev.nymph.auto.core.model.Script
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** ScriptStore 持久化行为（临时目录，纯 JVM）。 */
class ScriptStoreTest {

    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    private fun script(name: String, steps: Int = 2) = Script(
        name = name,
        actions = List(steps) { Action(type = ActionType.TAP, x = 10.0 + it, y = 20.0) },
    )

    @Test
    fun `保存-列表-读取-删除 往返`() {
        val store = ScriptStore(tmp.newFolder())
        store.save(script("测试脚本A", 3))
        store.save(script("脚本B", 1))

        val list = store.list()
        assertEquals(2, list.size)
        // 保存时间倒序：B 后保存排最前
        assertEquals("脚本B", list[0].name)
        assertEquals(1, list[0].steps)
        assertEquals(3, list[1].steps)

        val loaded = store.load("测试脚本A")
        assertNotNull(loaded)
        assertEquals(3, loaded!!.actions.size)
        assertEquals(10.0, loaded.actions[0].x, 0.001)

        assertTrue(store.delete("测试脚本A"))
        assertNull(store.load("测试脚本A"))
        assertEquals(1, store.list().size)
        assertFalse(store.delete("不存在的脚本"))
    }

    @Test
    fun `同名覆盖与坏文件跳过`() {
        val dir = tmp.newFolder()
        val store = ScriptStore(dir)
        store.save(script("同名", 2))
        store.save(script("同名", 5))
        assertEquals(1, store.list().size)
        assertEquals(5, store.load("同名")!!.actions.size)

        // 手工放入坏文件：列表跳过它，但不应崩溃
        File(dir, "broken.json").writeText("{ 不是合法 json")
        assertEquals(1, store.list().size)
    }

    @Test
    fun `文件名净化与空名兜底`() {
        assertEquals("a_b", ScriptStore.safeName("a/b"))
        assertEquals("script", ScriptStore.safeName(""))
        assertEquals("script", ScriptStore.safeName("///"))
        val weird = ScriptStore.safeName("我的/脚本:v1")
        assertTrue(weird.none { it == '/' || it == ':' })
        val store = ScriptStore(tmp.newFolder())
        val f = store.save(script(weird))
        assertTrue(f.exists())
        assertEquals(ScriptCodec.decode(f.readText())!!.name, weird)
    }

    @Test
    fun `目录不存在时自动创建`() {
        val dir = File(tmp.newFolder(), "nested/scripts")
        val store = ScriptStore(dir)
        store.save(script("深目录", 1))
        assertTrue(dir.isDirectory)
        assertEquals(1, store.list().size)
    }

    @Test
    fun `步数统计含嵌套子动作与监听（行分隔脚本 3 组 57 步口径）`() {
        val store = ScriptStore(tmp.newFolder())
        val nested = Script(
            name = "嵌套脚本",
            actions = listOf(
                Action(
                    type = ActionType.RUN_ACTIONS,
                    children = List(2) { Action(type = ActionType.TAP) },
                    listeners = dev.nymph.auto.core.model.Listeners(
                        beforeAction = listOf(Action(type = ActionType.TOAST, text = "hi")),
                    ),
                ),
            ),
        )
        // 1 顶层组 + 2 子动作 + 1 监听动作 = 4（而非顶层 actions.size = 1）
        assertEquals(1, nested.actions.size)
        assertEquals(4, nested.totalActionCount())
        store.save(nested)
        assertEquals(4, store.list()[0].steps)
    }
}
