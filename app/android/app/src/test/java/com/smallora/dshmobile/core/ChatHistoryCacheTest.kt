package com.smallora.dshmobile.core

import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [ChatHistoryCache] 的 JVM 单测：目录布局、文件格式、roundtrip、损坏恢复、裁剪与容量淘汰。
 * 全部为同步接口，不需要 runBlocking；每个用例独立临时目录，@After 清理。
 */
class ChatHistoryCacheTest {

    private lateinit var tempDir: File

    /** 常用服务器键（与生产传入方式一致，走 companion serverKey 归一化）。 */
    private val serverKey = ChatHistoryCache.serverKey("http://127.0.0.1:3080")

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("chat-history-cache").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    // ---- 构造工具 ----

    private fun cache(limits: ChatHistoryCache.Limits = ChatHistoryCache.Limits()) =
        ChatHistoryCache(tempDir, limits)

    private fun event(seq: Long, type: String = "user/message", text: String = "消息-$seq"): JSONObject =
        JSONObject()
            .put("type", type)
            .put("seq", seq)
            .put("time", 1_000L + seq)
            .put("data", JSONObject().put("message", messageContent(text)))

    private fun messageContent(text: String): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))

    private fun textOf(event: JSONObject): String = event
        .getJSONObject("data")
        .getJSONObject("message")
        .getJSONArray("content")
        .getJSONObject(0)
        .optString("text")

    private fun history(
        sessionId: String = "s-1",
        serverKey: String = this.serverKey,
        events: List<JSONObject> = listOf(event(1), event(2)),
        projections: JSONObject? = JSONObject().put("title", "标题"),
        cwd: String? = "/root/ws",
        hasMoreOlder: Boolean = true,
        cursor: Long = 42L,
        updatedAt: Long = 1_765_000_000_000L,
    ) = ChatHistoryCache.CachedHistory(
        sessionId = sessionId,
        serverKey = serverKey,
        events = events,
        projections = projections,
        cwd = cwd,
        hasMoreOlder = hasMoreOlder,
        cursor = cursor,
        updatedAt = updatedAt,
    )

    private fun cacheFile(serverKey: String, sessionId: String): File =
        File(File(tempDir, serverKey), ChatHistoryCache.sessionFileName(sessionId) + ".json")

    private fun writeRaw(file: File, root: JSONObject) {
        file.parentFile?.mkdirs()
        file.writeText(root.toString(), Charsets.UTF_8)
    }

    private fun rawRoot(sessionId: String, version: Int = ChatHistoryCache.FORMAT_VERSION): JSONObject =
        JSONObject()
            .put("version", version)
            .put("sessionId", sessionId)
            .put("serverKey", serverKey)
            .put("cursor", 7L)
            .put("hasMoreOlder", false)
            .put("cwd", JSONObject.NULL)
            .put("updatedAt", 123L)
            .put("events", JSONArray())

    // ---- roundtrip / 文件格式 ----

    @Test
    fun roundTripKeepsAllFields() {
        val cache = cache()
        val projections = JSONObject().put("title", "标题").put("todos", JSONArray())
        val events = listOf(event(3, "assistant/message", "回复"), event(5, "user/message", "提问"))
        val saved = history(sessionId = "sess-a", events = events, projections = projections)
        cache.save(saved)

        val loaded = cache.load(saved.serverKey, "sess-a")
        assertNotNull(loaded)
        loaded!!
        assertEquals("sess-a", loaded.sessionId)
        assertEquals(saved.serverKey, loaded.serverKey)
        assertEquals(listOf(3L, 5L), loaded.events.map { it.optLong("seq") })
        assertEquals(listOf("回复", "提问"), loaded.events.map { textOf(it) })
        assertEquals(listOf("assistant/message", "user/message"), loaded.events.map { it.optString("type") })
        assertEquals("标题", loaded.projections?.optString("title"))
        assertEquals("/root/ws", loaded.cwd)
        assertTrue(loaded.hasMoreOlder)
        assertEquals(42L, loaded.cursor)
        assertEquals(1_765_000_000_000L, loaded.updatedAt)

        // 磁盘格式：version/sessionId/cursor/events 等字段按 SPEC §7 落盘
        val onDisk = JSONObject(cacheFile(saved.serverKey, "sess-a").readText(Charsets.UTF_8))
        assertEquals(ChatHistoryCache.FORMAT_VERSION, onDisk.getInt("version"))
        assertEquals("sess-a", onDisk.getString("sessionId"))
        assertEquals(42L, onDisk.getLong("cursor"))
        assertEquals(2, onDisk.getJSONArray("events").length())
    }

    @Test
    fun nullProjectionsAndCwdRoundTripAsNull() {
        val cache = cache()
        cache.save(history(sessionId = "s-1", projections = null, cwd = null, hasMoreOlder = false))
        val loaded = cache.load(serverKey, "s-1")
        assertNotNull(loaded)
        assertNull(loaded!!.projections)
        assertNull(loaded.cwd)
        assertFalse(loaded.hasMoreOlder)
    }

    // ---- 缺失 / 损坏 / 版本 / 会话不符 ----

    @Test
    fun loadUnknownSessionReturnsNull() {
        assertNull(cache().load(serverKey, "不存在的会话"))
    }

    @Test
    fun corruptedJsonIsDeletedAndReturnsNull() {
        val cache = cache()
        val file = cacheFile(serverKey, "s-1")
        file.parentFile?.mkdirs()
        file.writeText("{ 这不是 JSON", Charsets.UTF_8)
        assertNull(cache.load(serverKey, "s-1"))
        assertFalse(file.exists())
    }

    @Test
    fun versionMismatchIsDeletedAndReturnsNull() {
        val cache = cache()
        val file = cacheFile(serverKey, "s-1")
        writeRaw(file, rawRoot("s-1", version = ChatHistoryCache.FORMAT_VERSION + 1))
        assertNull(cache.load(serverKey, "s-1"))
        assertFalse(file.exists())
    }

    @Test
    fun sessionIdMismatchIsDeletedAndReturnsNull() {
        val cache = cache()
        val file = cacheFile(serverKey, "s-1")
        writeRaw(file, rawRoot("other-session"))
        assertNull(cache.load(serverKey, "s-1"))
        assertFalse(file.exists())
    }

    @Test
    fun loadNormalizesEventsSortsBySeqAndDeduplicates() {
        val cache = cache()
        val root = rawRoot("s-1").put(
            "events",
            JSONArray()
                .put(event(5)) // 文件内乱序
                .put(JSONObject().put("type", "no-seq")) // 无 seq → 排最前
                .put(7) // 非对象 → 丢弃
                .put("bad") // 非对象 → 丢弃
                .put(event(1))
                .put(event(3, text = "旧"))
                .put(event(3, text = "新")), // 同 seq 保留最后一个
        )
        writeRaw(cacheFile(serverKey, "s-1"), root)

        val loaded = cache.load(serverKey, "s-1")
        assertNotNull(loaded)
        assertEquals(listOf(-1L, 1L, 3L, 5L), loaded!!.events.map { it.optLong("seq", -1L) })
        assertEquals("新", textOf(loaded.events[2]))
    }

    // ---- 多服务器 / 多会话隔离 ----

    @Test
    fun entriesUnderDifferentServerKeysAndSessionsDoNotOverwrite() {
        val cache = cache()
        val keyA = ChatHistoryCache.serverKey("http://127.0.0.1:3080")
        val keyB = ChatHistoryCache.serverKey("https://other.local:8443")
        assertNotEquals(keyA, keyB)
        cache.save(history(sessionId = "s1", serverKey = keyA, events = listOf(event(1))))
        cache.save(history(sessionId = "s1", serverKey = keyB, events = listOf(event(2))))
        cache.save(history(sessionId = "s2", serverKey = keyA, events = listOf(event(3))))

        assertEquals(3, cache.stats().sessions)
        assertEquals(listOf(1L), cache.load(keyA, "s1")?.events?.map { it.optLong("seq") })
        assertEquals(listOf(2L), cache.load(keyB, "s1")?.events?.map { it.optLong("seq") })
        assertEquals(listOf(3L), cache.load(keyA, "s2")?.events?.map { it.optLong("seq") })
    }

    // ---- delete / clearAll / stats ----

    @Test
    fun deleteAndClearAllUpdateStats() {
        val cache = cache()
        cache.save(history(sessionId = "s1"))
        cache.save(history(sessionId = "s2"))
        assertEquals(2, cache.stats().sessions)
        assertTrue(cache.stats().bytes > 0)

        cache.delete(serverKey, "s1")
        assertNull(cache.load(serverKey, "s1"))
        assertEquals(1, cache.stats().sessions)

        cache.delete(serverKey, "不存在的会话") // 静默
        cache.clearAll()
        assertEquals(ChatHistoryCache.Stats(0, 0L), cache.stats())
        assertNull(cache.load(serverKey, "s2"))
    }

    @Test
    fun statsOnMissingRootIsZero() {
        val cache = ChatHistoryCache(File(tempDir, "not-created"))
        assertEquals(ChatHistoryCache.Stats(0, 0L), cache.stats())
    }

    // ---- 容量：会话数 / 总字节 / 单文件 ----

    @Test
    fun maxSessionsEvictsOldestFile() {
        val cache = cache(ChatHistoryCache.Limits(maxSessions = 2, maxTotalBytes = Long.MAX_VALUE))
        cache.save(history(sessionId = "old"))
        Thread.sleep(30)
        cache.save(history(sessionId = "mid"))
        Thread.sleep(30)
        cache.save(history(sessionId = "new"))

        assertEquals(2, cache.stats().sessions)
        assertNull(cache.load(serverKey, "old"))
        assertNotNull(cache.load(serverKey, "mid"))
        assertNotNull(cache.load(serverKey, "new"))
    }

    @Test
    fun recentlyReadSessionSurvivesEviction() {
        // LRU：load 即视为访问（刷新 mtime）——最近打开过的旧会话不应最先被淘汰
        val cache = cache(ChatHistoryCache.Limits(maxSessions = 2, maxTotalBytes = Long.MAX_VALUE))
        cache.save(history(sessionId = "idle"))
        Thread.sleep(30)
        cache.save(history(sessionId = "hot"))
        Thread.sleep(30)
        assertNotNull("读取应命中", cache.load(serverKey, "hot")) // 刷新 hot 的 mtime
        Thread.sleep(30)
        cache.save(history(sessionId = "newest"))

        assertEquals(2, cache.stats().sessions)
        assertNull("最早写入且未再读过的会话应被淘汰", cache.load(serverKey, "idle"))
        assertNotNull("最近读过的会话应保留", cache.load(serverKey, "hot"))
        assertNotNull(cache.load(serverKey, "newest"))
    }

    @Test
    fun maxTotalBytesEvictsOldestFiles() {
        // 先量一个文件的字节数，再按 2 倍预算写 3 个 → 至少淘汰最旧的 1 个
        val probe = cache()
        probe.save(history(sessionId = "probe"))
        val perFile = probe.stats().bytes
        probe.delete(serverKey, "probe")
        assertEquals(0L, probe.stats().bytes)

        val limit = perFile * 2
        val cache = cache(ChatHistoryCache.Limits(maxSessions = 100, maxTotalBytes = limit))
        cache.save(history(sessionId = "a"))
        Thread.sleep(30)
        cache.save(history(sessionId = "b"))
        Thread.sleep(30)
        cache.save(history(sessionId = "c"))

        assertTrue("总字节应被压到上限内，实际 ${cache.stats().bytes}", cache.stats().bytes <= limit)
        assertNull(cache.load(serverKey, "a"))
        assertNotNull(cache.load(serverKey, "b"))
        assertNotNull(cache.load(serverKey, "c"))
    }

    @Test
    fun maxFileBytesTrimsOldestEventsAndForcesHasMoreOlder() {
        val events = (1L..20L).map { event(it, text = "x".repeat(200)) }
        val cache = cache(ChatHistoryCache.Limits(maxFileBytes = 1_500))
        cache.save(history(sessionId = "s", events = events, hasMoreOlder = false))

        val file = cacheFile(serverKey, "s")
        assertTrue("单文件不应超过 maxFileBytes，实际 ${file.length()}", file.length() <= 1_500)

        val loaded = cache.load(serverKey, "s")
        assertNotNull(loaded)
        assertTrue("应裁剪掉最旧事件", loaded!!.events.isNotEmpty() && loaded.events.size < events.size)
        assertTrue("裁剪后必须标记 hasMoreOlder", loaded.hasMoreOlder)
        assertEquals("保留的应是最新事件", 20L, loaded.events.last().optLong("seq"))
        assertTrue("最旧事件应被丢弃", loaded.events.first().optLong("seq") > 1L)
    }

    @Test
    fun maxEventsPerSessionTrimsOldestOnSave() {
        // 防御：调用方传了超量事件时，存储层按条数上限保留最新一段并标记「还有更早」
        val cache = cache(
            ChatHistoryCache.Limits(maxEventsPerSession = 10, maxFileBytes = Long.MAX_VALUE),
        )
        val events = (1L..30L).map { event(it) }
        cache.save(history(sessionId = "s", events = events, hasMoreOlder = false))

        val loaded = cache.load(serverKey, "s")
        assertNotNull(loaded)
        assertEquals(10, loaded!!.events.size)
        assertEquals("保留的应是最新事件", 21L, loaded.events.first().optLong("seq"))
        assertEquals(30L, loaded.events.last().optLong("seq"))
        assertTrue("裁剪后必须标记 hasMoreOlder", loaded.hasMoreOlder)
    }

    // ---- 临时文件残留 ----

    @Test
    fun leavesOnlyJsonFilesWithoutTemporaryResidue() {
        val cache = cache()
        cache.save(history(sessionId = "s1"))
        cache.save(history(sessionId = "../危险 会话", serverKey = ChatHistoryCache.serverKey("http://other:9/")))

        val files = tempDir.walkTopDown().filter { it.isFile }.toList()
        assertTrue(files.isNotEmpty())
        for (file in files) {
            assertTrue("目录中不应有非 json 残留：${file.name}", file.name.endsWith(".json"))
        }
    }

    // ---- 路径安全 ----

    @Test
    fun serverKeyIsFilesystemSafeStableAndDistinct() {
        assertEquals("unknown", ChatHistoryCache.serverKey(""))
        assertEquals("unknown", ChatHistoryCache.serverKey("   "))
        assertEquals("unknown", ChatHistoryCache.serverKey("/"))

        val base = "http://127.0.0.1:3080"
        assertEquals(ChatHistoryCache.serverKey(base), ChatHistoryCache.serverKey("  $base  "))
        assertEquals(ChatHistoryCache.serverKey(base), ChatHistoryCache.serverKey("$base/"))

        val weird = listOf(
            base,
            "https://127.0.0.1:3080",
            "https://例子.example.com/路径?x=1",
            "http://user:pass@host:8080/a/b",
            "not a url",
        ).map { ChatHistoryCache.serverKey(it) }
        assertEquals("不同 base 不应碰撞", weird.size, weird.toSet().size)
        for (key in weird) {
            assertTrue("serverKey 只允许安全字符：$key", Regex("^[a-z0-9._-]+$").matches(key))
            assertTrue("serverKey 长度应有界：$key", key.length <= 80)
            assertFalse("serverKey 不应包含 ..：$key", key.contains(".."))
        }
    }

    @Test
    fun sessionFileNameIsSafeStableAndDistinct() {
        // 安全 id 原样保留（UUID 是真实会话 id 形态）
        val uuid = "5f0c4a2e-9b1d-4c3a-8f2e-1a2b3c4d5e6f"
        assertEquals(uuid, ChatHistoryCache.sessionFileName(uuid))
        assertEquals(ChatHistoryCache.sessionFileName("a/b"), ChatHistoryCache.sessionFileName("a/b"))

        val unsafe = listOf("a/b", "a\\b", "中文会话", "../evil", "", "a b", "a:b", "a".repeat(81))
        val names = unsafe.map { ChatHistoryCache.sessionFileName(it) }
        for (name in names) {
            assertTrue("文件名只允许安全字符：$name", Regex("^[A-Za-z0-9_-]{1,80}$").matches(name))
            assertFalse(name.contains(".."))
        }
        assertEquals("不同 sessionId 不应碰撞", names.size, names.toSet().size)
        assertEquals("超长 id 应走 hash 名", 34, ChatHistoryCache.sessionFileName("a".repeat(81)).length)
    }
}
