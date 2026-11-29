package dev.nymph.auto.core.store

import dev.nymph.auto.core.model.Script
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * v3.2.4 存储完整性回归（纯 JVM）。
 *
 * 覆盖两条真实数据风险：
 *  1. 不同显示名净化后撞名（`Test/Run` 与 `Test:Run`）互相覆盖；
 *  2. 历史快照写入失败被静默忽略，主脚本照常推进 revision，回滚点出现空洞。
 */
class V324StorageIntegrityTest {

    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    @Test
    fun `净化撞名的两个不同脚本互不覆盖`() {
        val store = ScriptStore(tmp.newFolder("a"))
        store.save(Script(name = "Test/Run", description = "斜杠"))
        store.save(Script(name = "Test:Run", description = "冒号"))

        val list = store.list()
        assertEquals("两个脚本都要在列表里", 2, list.size)
        assertEquals("斜杠", store.load("Test/Run")?.description)
        assertEquals("冒号", store.load("Test:Run")?.description)
        // 第二个落点必须带哈希后缀，否则就是同名文件被覆盖
        val second = list.first { it.name == "Test:Run" }.file
        assertTrue("发生碰撞后应改用带后缀的文件名：${second.name}", second.name.startsWith("Test_Run-"))
    }

    @Test
    fun `同一脚本重复保存仍写回同一文件`() {
        val store = ScriptStore(tmp.newFolder("b"))
        val first = store.save(Script(name = "同一个", description = "a"))
        val second = store.save(Script(name = "同一个", description = "b"))
        assertEquals(first.absolutePath, second.absolutePath)
        assertEquals(1, store.list().size)
        assertEquals("b", store.load("同一个")?.description)
    }

    @Test
    fun `仓库历史跟随实际文件名且两个脚本互不串台`() {
        val root = tmp.newFolder("c")
        val store = ScriptStore(root)
        val repo = ScriptRepository(store, File(root, ".history"), keepVersions = 3)
        repo.save(Script(name = "Test/Run", description = "斜杠v1"))
        repo.save(Script(name = "Test/Run", description = "斜杠v2"))
        repo.save(Script(name = "Test:Run", description = "冒号v1"))
        repo.save(Script(name = "Test:Run", description = "冒号v2"))

        // 每个脚本各自一份历史，不能出现「两边都能看到对方快照」
        assertEquals(1, repo.versions("Test/Run").size)
        assertEquals(1, repo.versions("Test:Run").size)
        assertEquals("冒号v1", repo.restore("Test:Run", 1)?.description)
        assertEquals("斜杠v1", repo.restore("Test/Run", 1)?.description)
        assertEquals("冒号v2", store.load("Test:Run")?.description)
    }

    @Test
    fun `历史目录不可写时保存失败且不推进版本`() {
        val root = tmp.newFolder("d")
        val store = ScriptStore(root)
        // 用一个普通文件当父目录，确保 mkdirs / 建临时文件都失败
        val blocker = File(tmp.root, "blocker")
        blocker.writeText("x")
        val repo = ScriptRepository(store, File(blocker, "history"), keepVersions = 3)

        repo.save(Script(name = "R", description = "v1"))
        val err = runCatching {
            repo.save(Script(name = "R", description = "v2"))
        }.exceptionOrNull()

        assertTrue("快照失败必须显式失败，实际：$err", err is IOException)
        // 主脚本保持 v1：宁可本次保存失败，也不能在回滚点缺失时推进版本
        assertEquals(1, store.load("R")!!.revision)
        assertEquals("v1", store.load("R")!!.description)
    }

    @Test
    fun `load 与 delete 不会被同名净化文件串台`() {
        val store = ScriptStore(tmp.newFolder("f"))
        store.save(Script(name = "Test/Run", description = "斜杠"))
        // 尚未创建 Test:Run：不得读到 Test/Run 的内容，也不得把它删掉
        assertEquals(null, store.load("Test:Run"))
        assertTrue(!store.delete("Test:Run"))
        assertEquals("斜杠", store.load("Test/Run")?.description)
        assertEquals(1, store.list().size)
    }

    @Test
    fun `并发保存同名脚本版本号严格递增且历史不重复`() {
        val root = tmp.newFolder("e")
        val store = ScriptStore(root)
        val repo = ScriptRepository(store, File(root, ".history"), keepVersions = 50)
        val threads = 4
        val rounds = 8
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        try {
            repeat(threads) {
                pool.execute {
                    start.await()
                    repeat(rounds) {
                        runCatching { repo.save(Script(name = "并发", description = "x")) }
                    }
                    done.countDown()
                }
            }
            start.countDown()
            assertTrue("并发保存未在时限内完成", done.await(30, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        val finalRevision = store.load("并发")!!.revision
        assertEquals("串行事务下 revision 应等于成功保存次数", threads * rounds, finalRevision)
        val revisions = repo.versions("并发").map { it.revision }
        assertEquals("历史文件不能出现重复 revision", revisions.size, revisions.toSet().size)
        assertNotEquals(0, revisions.size)
    }
}
