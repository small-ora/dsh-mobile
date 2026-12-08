package com.smallora.dshmobile.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 对话历史本地缓存与 SessionRepository 的集成单测（SPEC `.ai/chat-history-cache/SPEC.md`）：
 * - AC1 先显示缓存（进程重启/无服务端帧也能看到历史）；
 * - AC2 快照增量合并（本地更早历史保留、不重复）；
 * - AC3 缺口用 session/page 有界补齐；
 * - AC4 向上翻页拉取更早并写回缓存；
 * - AC6 多服务器隔离；
 * - AC8 未装配缓存时保持旧行为（applySnapshot 语义、不发 session/page）。
 */
class ChatHistoryRepositoryTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("chat-history-test").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    // ------------------------------------------------------------ 测试用假 ApiClient

    private class FakeCacheApi : ApiClient() {
        val pageRequests = CopyOnWriteArrayList<JSONObject>()
        var pageResponder: (JSONObject) -> JSONObject = {
            JSONObject().put("records", JSONArray()).put("hasMore", false)
        }
        private val streamIds = AtomicInteger()
        private val endpoints = ConcurrentHashMap<String, String>()
        private val followQueue = ArrayDeque<JSONObject>()

        fun pushFollowFrames(vararg frames: JSONObject) {
            synchronized(followQueue) { frames.forEach { followQueue.addLast(it) } }
        }

        override suspend fun openStream(endpoint: String, args: JSONObject): String {
            val id = "stream-${streamIds.incrementAndGet()}"
            endpoints[id] = endpoint
            return id
        }

        override suspend fun pollStream(streamId: String, since: Long, waitMs: Long): StreamPoll {
            delay(5)
            if (endpoints[streamId] == "session/follow") {
                val frame = synchronized(followQueue) { if (followQueue.isEmpty()) null else followQueue.removeFirst() }
                if (frame != null) return StreamPoll(listOf(since to frame), since + 1, false, false, null)
            }
            return StreamPoll(emptyList(), since, false, false, null)
        }

        override suspend fun cancelStream(streamId: String) {
            endpoints.remove(streamId)
        }

        override suspend fun rpc(method: String, args: JSONObject): JSONObject {
            if (method == "session/page") {
                val request = args.objOrNull("request") ?: JSONObject()
                pageRequests.add(request)
                return pageResponder(request)
            }
            return JSONObject()
        }

        override suspend fun rpcArray(method: String, args: JSONObject): JSONArray = JSONArray()

        fun pageBeforeSeqs(): List<Long> = pageRequests.map { it.longOr("beforeSeq", -1L) }
    }

    // ------------------------------------------------------------ 测试数据构造

    private companion object {
        const val SERVER = "http://test:8790"

        fun userEvent(seq: Long, text: String): JSONObject = JSONObject(
            """
            {"type":"user/message","seq":$seq,"time":$seq,
             "data":{"source":{"kind":"user"},"message":{"role":"user",
               "content":[{"type":"text","text":"$text"}]}}}
            """.trimIndent(),
        )

        fun assistantEvent(seq: Long, text: String): JSONObject = JSONObject(
            """
            {"type":"assistant/message","seq":$seq,"time":$seq,
             "data":{"message":{"role":"assistant","content":[{"type":"text","text":"$text"}]}}}
            """.trimIndent(),
        )

        fun records(events: List<JSONObject>): JSONArray {
            val array = JSONArray()
            for (event in events) array.put(JSONObject().put("type", "event").put("event", event))
            return array
        }

        fun snapshot(
            cursor: Long,
            hasMore: Boolean,
            events: List<JSONObject> = emptyList(),
            title: String? = null,
        ): JSONObject {
            val value = JSONObject()
                .put("type", "snapshot")
                .put("cursor", cursor)
                .put("hasMore", hasMore)
                .put("records", records(events))
            if (title != null) {
                value.put(
                    "projections",
                    JSONObject().put("values", JSONObject().put("title", title)),
                )
            }
            return value
        }

        fun page(events: List<JSONObject>, hasMore: Boolean): JSONObject =
            JSONObject().put("records", records(events)).put("hasMore", hasMore)

        fun emptyPage(): JSONObject = JSONObject().put("records", JSONArray()).put("hasMore", false)

        fun newApi(server: String = SERVER): FakeCacheApi = FakeCacheApi().also {
            it.setSession(server, "token")
        }

        fun assistantStreamFrame(frame: JSONObject): JSONObject =
            JSONObject().put("type", "assistant-stream").put("frame", frame)

        fun await(timeoutMs: Long = 5_000, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (condition()) return
                Thread.sleep(10)
            }
            assertTrue("等待条件超时", condition())
        }

        fun keys(state: ChatUiState): List<String> = state.items.map { it.key }

        fun seedCache(cache: ChatHistoryCache, events: List<JSONObject>, hasMoreOlder: Boolean, cursor: Long) {
            cache.save(
                ChatHistoryCache.CachedHistory(
                    sessionId = "s1",
                    serverKey = ChatHistoryCache.serverKey(SERVER),
                    events = events,
                    projections = JSONObject().put("title", "本地标题"),
                    cwd = "/root/w",
                    hasMoreOlder = hasMoreOlder,
                    cursor = cursor,
                    updatedAt = 1L,
                ),
            )
        }
    }

    // ------------------------------------------------------------ AC1：先显示缓存

    @Test
    fun cachedHistoryIsShownWithoutServerFrames() = runBlocking {
        val cache = ChatHistoryCache(root)
        seedCache(cache, listOf(userEvent(1, "缓存问"), assistantEvent(2, "缓存答")), hasMoreOlder = true, cursor = 2)
        val api = newApi()
        val repo = SessionRepository(api, null, cache)
        try {
            repo.openSession("s1")
            await { repo.chatState("s1").value.items.size == 2 }
            val state = repo.chatState("s1").value
            assertEquals("本地标题", state.title)
            assertEquals("缓存问", (state.items[0] as ChatItem.User).text)
            assertEquals("缓存答", (state.items[1] as ChatItem.Assistant).text)
            assertEquals(2, repo.cachedEventCount("s1"))
            assertTrue("缓存更早历史存在时应可继续向上翻页", state.hasMore)
        } finally {
            repo.stop()
        }
    }

    // ------------------------------------------------------------ AC2：快照增量合并

    @Test
    fun snapshotMergesWithCachedOlderHistory() = runBlocking {
        val cache = ChatHistoryCache(root)
        seedCache(cache, listOf(userEvent(1, "一"), assistantEvent(2, "二"), userEvent(3, "三")), hasMoreOlder = false, cursor = 3)
        val api = newApi()
        api.pushFollowFrames(
            snapshot(5, hasMore = true, events = listOf(userEvent(4, "四"), assistantEvent(5, "五")), title = "服务端标题"),
        )
        val repo = SessionRepository(api, null, cache)
        try {
            repo.openSession("s1")
            await { repo.chatState("s1").value.items.size == 5 }
            val state = repo.chatState("s1").value
            assertEquals(listOf("e:1", "e:2", "e:3", "e:4", "e:5"), keys(state))
            assertEquals("一", (state.items[0] as ChatItem.User).text)
            assertEquals("五", (state.items[4] as ChatItem.Assistant).text)
            assertEquals("服务端标题", state.title)
            assertTrue("缓存无缺口时不需要 session/page", api.pageRequests.isEmpty())
            assertEquals(5, repo.cachedEventCount("s1"))
        } finally {
            repo.stop()
        }
    }

    // ------------------------------------------------------------ AC3：缺口补齐

    @Test
    fun gapBetweenCacheAndSnapshotIsFilledViaSessionPage() = runBlocking {
        val cache = ChatHistoryCache(root)
        seedCache(cache, listOf(userEvent(1, "一"), assistantEvent(2, "二"), userEvent(3, "三")), hasMoreOlder = false, cursor = 3)
        val api = newApi()
        api.pageResponder = { request ->
            if (request.longOr("beforeSeq", -1L) == 10L) {
                page(
                    listOf(
                        userEvent(4, "四"),
                        assistantEvent(5, "五"),
                        userEvent(6, "六"),
                        assistantEvent(7, "七"),
                        userEvent(8, "八"),
                        assistantEvent(9, "九"),
                    ),
                    hasMore = true,
                )
            } else {
                emptyPage()
            }
        }
        api.pushFollowFrames(
            snapshot(12, hasMore = true, events = listOf(userEvent(10, "十"), assistantEvent(11, "十一"), userEvent(12, "十二"))),
        )
        val repo = SessionRepository(api, null, cache)
        try {
            repo.openSession("s1")
            await { repo.chatState("s1").value.items.size == 12 }
            val state = repo.chatState("s1").value
            assertEquals((1L..12L).map { "e:$it" }, keys(state))
            assertEquals(1, api.pageRequests.size)
            val request = api.pageRequests.single()
            assertEquals("缺口应从快照最小 seq 向更早方向拉", 10L, request.longOr("beforeSeq", -1L))
            assertEquals("throughSeq 用快照 cursor", 12L, request.longOr("throughSeq", -1L))
        } finally {
            repo.stop()
        }
    }

    // ------------------------------------------------------------ AC4：翻页拉取更早 + 写回缓存

    @Test
    fun loadOlderFetchesBeforeCachedMinAndPersists() = runBlocking {
        val cache = ChatHistoryCache(root)
        seedCache(cache, listOf(userEvent(5, "五"), assistantEvent(6, "六")), hasMoreOlder = true, cursor = 6)
        val api = newApi()
        api.pageResponder = { page(listOf(userEvent(3, "三"), assistantEvent(4, "四")), hasMore = false) }
        val repo = SessionRepository(api, null, cache)
        try {
            repo.openSession("s1")
            await { repo.chatState("s1").value.items.size == 2 }
            repo.loadOlder("s1")
            await { repo.chatState("s1").value.items.size == 4 }
            val state = repo.chatState("s1").value
            assertEquals(listOf("e:3", "e:4", "e:5", "e:6"), keys(state))
            assertFalse("服务端已无更早记录", state.hasMore)
            val request = api.pageRequests.single()
            assertEquals(5L, request.longOr("beforeSeq", -1L))
            assertEquals(6L, request.longOr("throughSeq", -1L))
            assertEquals(30, request.longOr("maxMessages", -1L).toInt())

            repo.closeSession("s1")
            val saved = cache.load(ChatHistoryCache.serverKey(SERVER), "s1")
            assertEquals(4, saved?.events?.size)
            assertFalse("翻页结果应写回缓存", saved!!.hasMoreOlder)
        } finally {
            repo.stop()
        }
    }

    // ------------------------------------------------------------ AC1/AC2：落盘 + 进程重启后仍可见

    @Test
    fun liveEventsAreCachedAndSurviveProcessRestart() = runBlocking {
        val cache = ChatHistoryCache(root)
        seedCache(cache, listOf(userEvent(1, "一"), assistantEvent(2, "二")), hasMoreOlder = false, cursor = 2)
        val api = newApi()
        api.pushFollowFrames(
            snapshot(3, hasMore = true, events = listOf(userEvent(3, "三"))),
            JSONObject().put("type", "event").put("event", assistantEvent(4, "四")),
        )
        val first = SessionRepository(api, null, cache)
        try {
            first.openSession("s1")
            await { first.chatState("s1").value.items.size == 4 }
            first.closeSession("s1")
        } finally {
            first.stop()
        }
        val saved = cache.load(ChatHistoryCache.serverKey(SERVER), "s1")
        assertEquals(4, saved?.events?.size)

        // 模拟进程重启：新仓库 + 不返回任何服务端帧，历史仍应来自磁盘
        val api2 = newApi()
        val second = SessionRepository(api2, null, cache)
        try {
            second.openSession("s1")
            await { second.chatState("s1").value.items.size == 4 }
            assertEquals(listOf("e:1", "e:2", "e:3", "e:4"), keys(second.chatState("s1").value))
        } finally {
            second.stop()
        }
    }

    // ------------------------------------------------------------ AC6：多服务器隔离

    @Test
    fun cacheIsScopedByServer() = runBlocking {
        val cache = ChatHistoryCache(root)
        seedCache(cache, listOf(userEvent(1, "服务器 A 的消息")), hasMoreOlder = false, cursor = 1)

        val apiB = newApi("http://other:8790")
        val repoB = SessionRepository(apiB, null, cache)
        try {
            repoB.openSession("s1")
            Thread.sleep(120)
            assertTrue("不同服务器的同 sessionId 不得串缓存", repoB.chatState("s1").value.items.isEmpty())
        } finally {
            repoB.stop()
        }

        val apiA = newApi()
        val repoA = SessionRepository(apiA, null, cache)
        try {
            repoA.openSession("s1")
            await { repoA.chatState("s1").value.items.size == 1 }
            assertEquals("服务器 A 的消息", (repoA.chatState("s1").value.items.single() as ChatItem.User).text)
        } finally {
            repoA.stop()
        }
    }

    // ------------------------------------------------------------ AC8：未装配缓存时行为不变

    @Test
    fun withoutCacheRepositoryKeepsLegacySnapshotBehavior() = runBlocking {
        val api = newApi()
        api.pushFollowFrames(
            snapshot(5, hasMore = false, events = listOf(userEvent(4, "四"), assistantEvent(5, "五"))),
        )
        val repo = SessionRepository(api, null, null)
        try {
            repo.openSession("s1")
            await { repo.chatState("s1").value.items.size == 2 }
            val state = repo.chatState("s1").value
            assertEquals(listOf("e:4", "e:5"), keys(state))
            assertFalse("无缓存时不显示向上翻页", state.hasMore)
            assertTrue(api.pageRequests.isEmpty())
            assertEquals(0, repo.cachedEventCount("s1"))
        } finally {
            repo.stop()
        }
    }

    // ------------------------------------------------------------ 审查回归：内存索引不因落盘上限裁剪（P0）

    @Test
    fun loadOlderStillWorksAfterIndexExceedsCacheCap() = runBlocking {
        val cache = ChatHistoryCache(root)
        val seeded = (501L..1000L).map { seq ->
            if (seq % 2 == 0L) assistantEvent(seq, "m$seq") else userEvent(seq, "m$seq")
        }
        cache.save(
            ChatHistoryCache.CachedHistory(
                sessionId = "s1",
                serverKey = ChatHistoryCache.serverKey(SERVER),
                events = seeded,
                projections = JSONObject().put("title", "长会话"),
                cwd = null,
                hasMoreOlder = true,
                cursor = 1000L,
                updatedAt = 1L,
            ),
        )
        val api = newApi()
        api.pageResponder = { request ->
            if (request.longOr("beforeSeq", -1L) == 501L) {
                page((401L..500L).map { seq -> userEvent(seq, "m$seq") }, hasMore = true)
            } else {
                emptyPage()
            }
        }
        val repo = SessionRepository(api, null, cache)
        try {
            repo.openSession("s1")
            await { repo.chatState("s1").value.items.size == 500 }
            repo.loadOlder("s1")
            // 关键回归：刚拉到的 401..500 不得被 500 条上限裁掉（否则界面无进展、无限重复请求）
            await { repo.chatState("s1").value.items.size == 600 }
            val state = repo.chatState("s1").value
            assertEquals("e:401", state.items.first().key)
            assertTrue("更早历史仍应可继续翻", state.hasMore)
            assertEquals(600, repo.cachedEventCount("s1"))

            // 落盘仍遵守每会话 500 条：只裁磁盘、不裁内存/UI
            repo.closeSession("s1")
            val saved = cache.load(ChatHistoryCache.serverKey(SERVER), "s1")
            assertEquals(500, saved?.events?.size)
            assertEquals(501L, saved!!.events.first().optLong("seq"))
            assertTrue(saved.hasMoreOlder)
        } finally {
            repo.stop()
        }
    }

    // ------------------------------------------------------------ 审查回归：流式项（不落盘）不被翻页抹掉（P1）

    @Test
    fun streamingItemSurvivesLoadOlder() = runBlocking {
        val cache = ChatHistoryCache(root)
        seedCache(cache, listOf(userEvent(5, "五"), assistantEvent(6, "六")), hasMoreOlder = true, cursor = 6)
        val api = newApi()
        api.pageResponder = { page(listOf(userEvent(3, "三"), assistantEvent(4, "四")), hasMore = false) }
        api.pushFollowFrames(
            assistantStreamFrame(JSONObject().put("type", "start").put("attemptId", "a1").put("revision", 1)),
            assistantStreamFrame(
                JSONObject().put("type", "chunk").put("attemptId", "a1").put("index", 0)
                    .put("chunk", JSONObject().put("type", "text-delta").put("text", "正在回答")),
            ),
        )
        val repo = SessionRepository(api, null, cache)
        try {
            repo.openSession("s1")
            await { repo.chatState("s1").value.items.any { it.key == ChatReducer.STREAMING_KEY } }
            repo.loadOlder("s1")
            await { repo.chatState("s1").value.items.size == 5 }
            val streaming = repo.chatState("s1").value.items.last() as ChatItem.Assistant
            assertEquals(ChatReducer.STREAMING_KEY, streaming.key)
            assertEquals("正在回答", streaming.text)
        } finally {
            repo.stop()
        }
    }

    @Test
    fun assistantStreamFramesAreNotCached() = runBlocking {
        val cache = ChatHistoryCache(root)
        val api = newApi()
        api.pushFollowFrames(
            snapshot(1, hasMore = false, events = listOf(userEvent(1, "一"))),
            assistantStreamFrame(JSONObject().put("type", "start").put("attemptId", "a1").put("revision", 1)),
            assistantStreamFrame(
                JSONObject().put("type", "chunk").put("attemptId", "a1").put("index", 0)
                    .put("chunk", JSONObject().put("type", "text-delta").put("text", "流式文本")),
            ),
        )
        val repo = SessionRepository(api, null, cache)
        try {
            repo.openSession("s1")
            await { repo.chatState("s1").value.items.any { it.key == ChatReducer.STREAMING_KEY } }
            repo.closeSession("s1")
            val saved = cache.load(ChatHistoryCache.serverKey(SERVER), "s1")
            assertEquals("流式增量帧不落盘", 1, saved?.events?.size)
            assertEquals("user/message", saved!!.events.single().optString("type"))
        } finally {
            repo.stop()
        }
    }

    // ------------------------------------------------------------ 审查回归：清缓存不得被已打开会话写回

    @Test
    fun clearChatCacheDropsFilesAndInMemoryIndex() = runBlocking {
        val cache = ChatHistoryCache(root)
        seedCache(cache, listOf(userEvent(1, "一"), assistantEvent(2, "二")), hasMoreOlder = false, cursor = 2)
        val repo = SessionRepository(newApi(), null, cache)
        try {
            repo.openSession("s1")
            await { repo.chatState("s1").value.items.size == 2 }
            repo.clearChatCache()
            assertEquals(0, repo.cachedEventCount("s1"))
            assertEquals(0, cache.stats().sessions)
            repo.closeSession("s1")
            assertEquals("清空后不得被已打开会话写回", 0, cache.stats().sessions)
        } finally {
            repo.stop()
        }
    }

    // ------------------------------------------------------------ AC2：快照合并不清掉本地投影/cwd

    @Test
    fun snapshotMergeKeepsCachedProjectionsAndCwd() = runBlocking {
        val cache = ChatHistoryCache(root)
        cache.save(
            ChatHistoryCache.CachedHistory(
                sessionId = "s1",
                serverKey = ChatHistoryCache.serverKey(SERVER),
                events = listOf(userEvent(1, "一"), assistantEvent(2, "二")),
                projections = JSONObject().put("title", "本地标题"),
                cwd = "/root/w",
                hasMoreOlder = true,
                cursor = 2L,
                updatedAt = 1L,
            ),
        )
        val api = newApi()
        api.pushFollowFrames(snapshot(4, hasMore = true, events = listOf(userEvent(3, "三"), assistantEvent(4, "四"))))
        val repo = SessionRepository(api, null, cache)
        try {
            repo.openSession("s1")
            await { repo.chatState("s1").value.items.size == 4 }
            val state = repo.chatState("s1").value
            assertEquals("本地标题", state.title)
            assertEquals("/root/w", state.cwd)
        } finally {
            repo.stop()
        }
    }

    // ------------------------------------------------------------ 缓存损坏不崩溃（集成层）

    @Test
    fun corruptedCacheFileDoesNotBreakOpen() = runBlocking {
        val cache = ChatHistoryCache(root)
        val dir = File(root, ChatHistoryCache.serverKey(SERVER))
        dir.mkdirs()
        File(dir, ChatHistoryCache.sessionFileName("s1") + ".json").writeText("{not-json")
        val api = newApi()
        api.pushFollowFrames(snapshot(2, hasMore = false, events = listOf(userEvent(1, "一"), assistantEvent(2, "二"))))
        val repo = SessionRepository(api, null, cache)
        try {
            repo.openSession("s1")
            await { repo.chatState("s1").value.items.size == 2 }
            assertEquals(listOf("e:1", "e:2"), keys(repo.chatState("s1").value))
        } finally {
            repo.stop()
        }
    }
}
