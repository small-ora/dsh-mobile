package com.smallora.dshmobile.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本地历史缓存与 reducer 的合并语义单测（纯函数，JVM）：
 * - `replayHistory` 与服务端 opening snapshot 的重放结果一致（先显示缓存不改变语义）；
 * - 保留 pending/queued/permission 等非历史字段；
 * - 事件按 seq 升序重放、重复 seq 不重复出条目；
 * - `applyAssistantStreamBaseline` 恢复进行中的流式文本。
 */
class ChatHistoryMergeTest {

    private fun userEvent(seq: Long, text: String, time: Long = seq): JSONObject = JSONObject(
        """
        {"type":"user/message","seq":$seq,"time":$time,
         "data":{"source":{"kind":"user"},"message":{"role":"user",
           "content":[{"type":"text","text":"$text"}]}}}
        """.trimIndent(),
    )

    private fun assistantEvent(seq: Long, text: String, time: Long = seq): JSONObject = JSONObject(
        """
        {"type":"assistant/message","seq":$seq,"time":$time,
         "data":{"message":{"role":"assistant","content":[{"type":"text","text":"$text"}]}}}
        """.trimIndent(),
    )

    private fun turnEnd(seq: Long): JSONObject = JSONObject(
        """{"type":"turn/end","seq":$seq,"time":$seq,"data":{"reason":{"kind":"success"}}}""",
    )

    private fun records(vararg events: JSONObject): JSONArray {
        val array = JSONArray()
        for (event in events) array.put(JSONObject().put("type", "event").put("event", event))
        return array
    }

    /** 构造 projections.values（快照里的投影值；缓存保存的也是这一层）。 */
    private fun projections(title: String? = null, goal: JSONObject? = null): JSONObject {
        val values = JSONObject()
        if (title != null) values.put("title", title)
        if (goal != null) values.put("goal", goal)
        values.put("todos", JSONArray().put(JSONObject().put("content", "步骤").put("status", "pending")))
        return values
    }

    private fun snapshot(
        cursor: Long,
        hasMore: Boolean,
        projectionValues: JSONObject? = null,
        recordArray: JSONArray? = null,
        cwd: String? = null,
        assistantStream: JSONObject? = null,
    ): JSONObject {
        val value = JSONObject()
            .put("type", "snapshot")
            .put("cursor", cursor)
            .put("hasMore", hasMore)
        cwd?.let { value.put("header", JSONObject().put("cwd", it)) }
        if (recordArray != null) value.put("records", recordArray)
        if (projectionValues != null) {
            value.put("projections", JSONObject().put("asOfSeq", 9).put("values", projectionValues))
        }
        if (assistantStream != null) value.put("assistantStream", assistantStream)
        return value
    }

    @Test
    fun replayHistoryMatchesSnapshotSemantics() {
        val events = listOf(userEvent(1, "你好"), assistantEvent(2, "你好！"), turnEnd(3))
        val projectionValues = projections(title = "缓存标题")
        val base = ChatReducer.initial("s1")

        val replayed = ChatReducer.replayHistory(base, events, projectionValues, "/root/w", hasMore = true)
        val fromSnapshot = ChatReducer.applySnapshot(
            base,
            snapshot(
                cursor = 3,
                hasMore = true,
                projectionValues = projectionValues,
                recordArray = records(userEvent(1, "你好"), assistantEvent(2, "你好！"), turnEnd(3)),
                cwd = "/root/w",
            ),
        )

        assertEquals(fromSnapshot.items, replayed.items)
        assertEquals("缓存标题", replayed.title)
        assertEquals(fromSnapshot.title, replayed.title)
        assertEquals("步骤", replayed.todos.single().content)
        assertEquals("/root/w", replayed.cwd)
        assertTrue(replayed.hasMore)
        // turn/end(success) 不出条目：用户 + 助手两条
        assertEquals(2, replayed.items.size)
        assertFalse(replayed.running)
    }

    @Test
    fun replayHistoryKeepsNonHistoryFields() {
        val base = ChatReducer.initial("s1").copy(
            title = "会话列表标题",
            error = "发送失败",
            dismissedGoalId = "g1",
            hasMore = true,
            queued = listOf(QueuedMessage("q1", "排队消息", emptyList())),
            pending = listOf(
                PendingRequest(
                    kind = "approval",
                    eventId = "e1",
                    sessionId = "s1",
                    toolName = "bash",
                    reason = "要执行",
                    questions = emptyList(),
                    at = 1L,
                ),
            ),
            permission = PermissionState("workspace-write", emptyList()),
            commands = listOf(CommandInfo("compact", "压缩", null)),
        )

        val next = ChatReducer.replayHistory(base, listOf(userEvent(1, "hi")), null, null, hasMore = false)

        assertEquals("会话列表标题", next.title) // 无投影/标题事件时保留 base 标题
        assertEquals("发送失败", next.error)
        assertEquals("g1", next.dismissedGoalId)
        assertEquals("q1", next.queued.single().key)
        assertEquals("e1", next.pending.single().eventId)
        assertEquals("workspace-write", next.permission?.current)
        assertEquals("compact", next.commands.single().name)
        assertFalse(next.hasMore)
        assertEquals(1, next.items.size)
    }

    @Test
    fun replayHistoryDeduplicatesByEventKey() {
        // 同一 seq 重复出现（快照与实时事件可能重复到达）不应重复出条目
        val events = listOf(userEvent(1, "一次"), userEvent(1, "一次"), assistantEvent(2, "回复"))
        val state = ChatReducer.replayHistory(ChatReducer.initial("s1"), events, null, null, hasMore = false)
        assertEquals(2, state.items.size)
        assertEquals("e:1", state.items[0].key)
        assertEquals("e:2", state.items[1].key)
    }

    @Test
    fun replayHistoryAppliesProjectionThenGoalAndTodoEvents() {
        val goal = JSONObject()
            .put("goal", JSONObject().put("id", "g1").put("objective", "目标").put("phase", "active").put("revision", 1))
        val projectionValues = projections(title = "旧标题", goal = goal)
        val events = listOf(
            JSONObject("""{"type":"session/title","seq":2,"time":2,"data":{"title":"新标题"}}"""),
            JSONObject(
                """{"type":"goal/change","seq":3,"time":3,
                 "data":{"operation":"update","goal":{"id":"g1","objective":"目标2","phase":"paused","revision":2}}}""",
            ),
            JSONObject("""{"type":"todo/write","seq":4,"time":4,"data":{"todos":[{"content":"新步骤","status":"completed"}]}}"""),
        )
        val state = ChatReducer.replayHistory(ChatReducer.initial("s1"), events, projectionValues, null, hasMore = false)
        assertEquals("新标题", state.title)
        assertEquals("g1", state.goal?.id)
        assertEquals("paused", state.goal?.phase)
        assertEquals("新步骤", state.todos.single().content)
        assertEquals("completed", state.todos.single().status)
    }

    @Test
    fun replayHistoryIgnoresInjectedUserMessages() {
        val injected = JSONObject(
            """
            {"type":"user/message","seq":1,"time":1,
             "data":{"source":{"kind":"tool-jobs"},"message":{"role":"user",
               "content":[{"type":"text","text":"后台任务完成"}]}}}
            """.trimIndent(),
        )
        val state = ChatReducer.replayHistory(
            ChatReducer.initial("s1"),
            listOf(injected, userEvent(2, "人类消息")),
            null,
            null,
            hasMore = false,
        )
        assertEquals(1, state.items.size)
        assertEquals("人类消息", (state.items.single() as ChatItem.User).text)
    }

    @Test
    fun assistantStreamBaselineRestoresStreamingText() {
        val baseline = JSONObject().put(
            "activeAttempt",
            JSONObject().put(
                "stream",
                JSONArray()
                    .put(JSONObject().put("chunk", JSONObject().put("type", "text-delta").put("text", "正在")))
                    .put(JSONObject().put("chunk", JSONObject().put("type", "text-delta").put("text", "回答"))),
            ),
        )
        val state = ChatReducer.replayHistory(ChatReducer.initial("s1"), listOf(userEvent(1, "问")), null, null, false)
        val next = ChatReducer.applyAssistantStreamBaseline(
            state,
            snapshot(cursor = 1, hasMore = false, assistantStream = baseline),
        )
        val streaming = next.items.last() as ChatItem.Assistant
        assertEquals(ChatReducer.STREAMING_KEY, streaming.key)
        assertTrue(streaming.streaming)
        assertEquals("正在回答", streaming.text)
    }

    @Test
    fun assistantStreamBaselineWithoutActiveAttemptIsNoOp() {
        val state = ChatReducer.initial("s1").copy(title = "x")
        assertEquals(state, ChatReducer.applyAssistantStreamBaseline(state, snapshot(cursor = 0, hasMore = false)))
    }

    @Test
    fun replayHistoryKeepsStreamingItemWhenRequested() {
        // assistant-stream 帧不落盘：翻页/缺口补齐重建时必须保留正在生成的回答
        var base = ChatReducer.initial("s1").copy(items = listOf(ChatItem.User("e:1", "问", emptyList())))
        base = ChatReducer.applyAssistantStream(
            base,
            JSONObject("""{"type":"start","attemptId":"a1","revision":1}"""),
        )
        base = ChatReducer.applyAssistantStream(
            base,
            JSONObject("""{"type":"chunk","attemptId":"a1","index":0,"chunk":{"type":"text-delta","text":"正在回答"}}"""),
        )
        val replayed = ChatReducer.replayHistory(
            base,
            listOf(userEvent(1, "问"), assistantEvent(2, "更早的回复")),
            null,
            null,
            hasMore = true,
            keepStreaming = true,
        )
        assertEquals(3, replayed.items.size)
        val streaming = replayed.items.last() as ChatItem.Assistant
        assertEquals(ChatReducer.STREAMING_KEY, streaming.key)
        assertEquals("正在回答", streaming.text)
        assertTrue(streaming.streaming)

        // 不保留时（快照路径会用快照基线重建）流式项应被清掉
        val dropped = ChatReducer.replayHistory(
            base,
            listOf(userEvent(1, "问"), assistantEvent(2, "更早的回复")),
            null,
            null,
            hasMore = true,
            keepStreaming = false,
        )
        assertEquals(2, dropped.items.size)
    }

    @Test
    fun replayHistoryWithoutProjectionsKeepsGoalNull() {
        val state = ChatReducer.replayHistory(
            ChatReducer.initial("s1"),
            listOf(userEvent(1, "hi")),
            null,
            null,
            hasMore = false,
        )
        assertNull(state.goal)
        assertEquals("", state.title)
        assertEquals(1, state.items.size)
    }
}
