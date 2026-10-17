package dev.nymph.auto.core.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 多方言导入器的黄金样本测试（JVM，无 Android 依赖）。 */
class ImporterTest {

    private val zdjlScript = """
        {"name":"测试脚本","minVerCode":26000010,"screenWidth":1768,"screenHeight":800,
         "actions":[
           {"type":"点击","delay":500,"posData":{"x":"90.8%","y":"15.7%"},"duration":50},
           {"type":"滑动","posData":{"x":"10%","y":"20%"},"endPosData":{"x":"90%","y":"80%"},"duration":300},
           {"type":"点击图片","imageData":{"data":"__B64__"},"minSimilarPercent":82,"limitArea":"87.8% 11% 93.8% 22%"},
           {"type":"完全未知的动作","posData":{"x":"1%","y":"2%"}}
         ]}
    """.trimIndent()

    @Test
    fun `zdjl 方言导入基本动作并跳过未知类型`() {
        val r = Importer.importOrNull(zdjlScript)!!
        assertEquals("测试脚本", r.script.name)
        assertEquals(1768, r.script.refWidth)
        assertEquals(3, r.script.actions.size)
        assertTrue("note 应提示跳过", r.note.contains("跳过"))
        assertEquals(90.8, r.script.actions[0].x, 0.001)
        assertEquals(500L, r.script.actions[0].waitMs)
        assertEquals(90.0, r.script.actions[1].x2, 0.001)
        assertEquals("__B64__", r.script.actions[2].imageData)
        assertEquals(82, r.script.actions[2].imageSimilarity)
    }

    @Test
    fun `版本协商 - 脚本版本过高应拒绝`() {
        // 构造一个声明高于兼容基线（26000010）的 zdjl 脚本
        val future = zdjlScript.replace("26000010", "26999999")
        val r = Importer.import(future, curVerCode = 100)
        assertNull("来自更高版本的脚本应被拒绝", r.first)
        assertNotNull(r.second)
        assertTrue(r.second is Importer.Fail.VersionTooOld)
    }

    @Test
    fun `行格式截断修复`() {
        val line = """{"type":"点击","posData":{"x":"50%","y":"50%"},"condition":{"image":{"imageData":{"data":"AAAA"""
        val r = Importer.importOrNull(line)!!
        assertEquals(1, r.script.actions.size)
        assertTrue(r.note.contains("截断"))
    }

    @Test
    fun `空输入返回 Empty 失败`() {
        val r = Importer.import("   ")
        assertNull(r.first)
        assertTrue(r.second is Importer.Fail.Empty)
    }
}
