package com.smallora.dshmobile.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 会话状态仓库（core 唯一持有网络/流状态的地方；UI 只订阅 StateFlow）。
 *
 * 事件通道：$events 一个 StreamPump + 每个打开的会话一个 session/follow StreamPump，
 * 均为 HTTP 长轮询（SPEC v3，不依赖 WebSocket）。
 */
class SessionRepository(
    private val api: ApiClient,
    // store 当前未被仓库使用；保留契约构造签名（可为 null 以便 JVM 单测注入假 ApiClient）
    @Suppress("UNUSED_PARAMETER") private val store: SettingsStore? = null,
    /**
     * 对话历史本地缓存（SPEC `.ai/chat-history-cache/SPEC.md`）。
     * null = 完全走网络（保持旧行为，JVM 单测/未装配场景）。
     */
    private val cache: ChatHistoryCache? = null,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _sessions = MutableStateFlow<List<SessionRow>>(emptyList())
    val sessions: StateFlow<List<SessionRow>> = _sessions.asStateFlow()

    private val _connection = MutableStateFlow(ConnState(false, null, null))
    val connection: StateFlow<ConnState> = _connection.asStateFlow()

    private val _workspaces = MutableStateFlow<List<WorkspaceRow>>(emptyList())
    /** 当前会话集合按 cwd 聚合出的工作区列表（count 降序）。 */
    val workspaces: StateFlow<List<WorkspaceRow>> = _workspaces.asStateFlow()

    private val _workspaceInfos = MutableStateFlow<List<WorkspaceInfo>>(emptyList())
    /** DSH Workspace 注册表（workspace/follow 基线），供「新建会话」选择工作区。 */
    val workspaceInfos: StateFlow<List<WorkspaceInfo>> = _workspaceInfos.asStateFlow()

    private val _archivedSessionIds = MutableStateFlow<Set<String>>(emptySet())
    /** 已归档会话 id：归档后不再出现在列表/搜索里（随 workspace/follow 同步）。 */
    val archivedSessionIds: StateFlow<Set<String>> = _archivedSessionIds.asStateFlow()

    /** workspace/follow 的本地快照（Workspace 列表 + 归档集合）。 */
    private val workspaceSnapshot = MutableStateFlow(WorkspaceSnapshot())

    /** 未归档/非子 Agent 的全量会话；[sessions] 是它按归档集合过滤后的视图。 */
    private var allSessions: List<SessionRow> = emptyList()

    private val _selectedWorkspace = MutableStateFlow<String?>(null)
    /** 当前选中的工作区路径；null = 全部。 */
    val selectedWorkspace: StateFlow<String?> = _selectedWorkspace.asStateFlow()

    private val _filteredSessions = MutableStateFlow<List<SessionRow>>(emptyList())
    /** 按 selectedWorkspace 过滤后的会话（UI 会话列表直接消费这个）。 */
    val filteredSessions: StateFlow<List<SessionRow>> = _filteredSessions.asStateFlow()

    private val _pending = MutableStateFlow<List<PendingRequest>>(emptyList())
    val pending: StateFlow<List<PendingRequest>> = _pending.asStateFlow()

    private val _modelCatalog = MutableStateFlow<List<ModelOption>>(emptyList())
    val modelCatalog: StateFlow<List<ModelOption>> = _modelCatalog.asStateFlow()

    private val chatStates = ConcurrentHashMap<String, MutableStateFlow<ChatUiState>>()
    private val followers = ConcurrentHashMap<String, StreamPump>()
    private val startedSessions = ConcurrentHashMap.newKeySet<String>()

    /**
     * 打开会话期间的内存历史索引（seq → durable 事件，升序）；用于「先显示缓存 + 增量合并」。
     * [releaseSession] / [closeSession] / [stop] 时落盘并释放，内存占用与同时打开的会话数同阶。
     */
    private val histories = ConcurrentHashMap<String, SessionHistory>()

    /**
     * 已识别出的子 Agent 会话 id（只增不减，切换服务器/退出时清空）。
     * 会话列表已把它们过滤掉，但 `session/search` 只回 id + snippet，需要这份集合二次过滤（SPEC AC5）。
     */
    private val subagentSessionIds = ConcurrentHashMap.newKeySet<String>()
    private val cursors = ConcurrentHashMap<String, Long>()
    private val minimumSeqs = ConcurrentHashMap<String, Long>()
    private val refreshing = AtomicBoolean(false)

    /** $events 单例泵的并发门闩：并发 ensureEvents 只创建/启动一次（避免开两条流，审查 P2）。 */
    private val eventsGate = SingleFlightGate { createEventsPump() }

    /** workspace/follow 单例泵（工作区列表 + 归档会话集合）。 */
    private val workspaceGate = SingleFlightGate { createWorkspacePump() }

    /** 进程级（仓库级）权限预设目录缓存：只请求一次 permissionPresets/catalog。 */
    private val permissionCatalog = MutableStateFlow<JSONObject?>(null)
    private val permissionCatalogMutex = Mutex()

    /** 会话运行期间的队列轮询（每 2s 刷新 inbox，停止生成即空闲不请求）。 */
    private val queuePollers = ConcurrentHashMap<String, Job>()

    // ---- 对外：会话列表 / 连接 / 待处理 / 模型 ----

    suspend fun refresh() {
        ensureEvents()
        ensureWorkspaceStream()
        try {
            val value = api.rpc("session/list", JSONObject().put("_request", JSONObject()))
            applySessionRows(Json.parseSessions(value))
            _connection.value = ConnState(true, api.currentServer, null)
        } catch (e: UnauthorizedException) {
            _connection.value = ConnState(false, api.currentServer, describeFailure(e))
            throw e
        } catch (e: Exception) {
            _connection.value = ConnState(false, api.currentServer, describeFailure(e))
            throw e
        }
        runCatching {
            _modelCatalog.value = Json.parseModelCatalog(api.rpc("session/modelCatalog", JSONObject()))
        }
        runCatching {
            _pending.value = api.pending().sortedBy { it.at }
            syncPendingToChats()
        }
    }

    private suspend fun refreshSessionsOnly() {
        if (!refreshing.compareAndSet(false, true)) return
        try {
            val value = api.rpc("session/list", JSONObject().put("_request", JSONObject()))
            applySessionRows(Json.parseSessions(value))
        } catch (_: Exception) {
            // 后台静默刷新失败不打扰 UI
        } finally {
            refreshing.set(false)
        }
    }

    // ---- 会话操作 ----

    /**
     * 新建会话；[workspaceId] 非空时加入指定 DSH Workspace（session/create 的 workspaceId 字段），
     * 为空则由 DSH 使用默认工作区/目录。
     */
    suspend fun createSession(workspaceId: String? = null): String? {
        return try {
            val request = JSONObject()
            workspaceId?.takeIf { it.isNotBlank() }?.let { request.put("workspaceId", it) }
            val value = api.rpc("session/create", JSONObject().put("request", request))
            val id = value.strOrNull("sessionId") ?: value.strOrNull("id")
            if (id.isNullOrEmpty()) null else {
                runCatching { refreshSessionsOnly() }
                id
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun rename(id: String, title: String): Boolean {
        return try {
            api.rpc(
                "session/rename",
                JSONObject().put(
                    "request",
                    JSONObject().put("sessionId", id).put("title", title),
                ),
            )
            updateRow(id) { it.copy(title = title) }
            updateChat(id) { it.copy(title = title) }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** 归档：现代 DSH 无 session/archive，走 workspace/archiveSession（interfaces §4）。 */
    suspend fun archive(id: String): Boolean {
        return try {
            val value = api.rpc(
                "workspace/archiveSession",
                JSONObject().put("request", JSONObject().put("sessionId", id)),
            )
            closeSession(id)
            // 上游返回完整归档集合；解析失败时本地兜底加入，保证列表立即隐藏
            applyArchivedSessionIds(parseArchivedSessionIds(value) ?: (_archivedSessionIds.value + id))
            true
        } catch (_: Exception) {
            false
        }
    }

    suspend fun search(q: String): List<SessionRow> {
        if (q.isBlank()) return emptyList()
        val value = api.rpc(
            "session/search",
            JSONObject().put("request", JSONObject().put("query", q)),
        )
        val items = value.arrOrNull("items") ?: return emptyList()
        val known = _sessions.value.associateBy { it.id }
        return items.toObjectList().mapNotNull { item ->
            val sessionId = item.strOrNull("sessionId") ?: return@mapNotNull null
            val snippet = item.strOrNull("snippet")
            val base = known[sessionId]
            if (base != null) {
                base.copy(preview = snippet ?: base.preview)
            } else {
                SessionRow(
                    id = sessionId,
                    title = item.strOrNull("title"),
                    preview = snippet,
                    updatedAt = item.longOr("updatedAt", 0L),
                    running = false,
                    blank = false,
                    parentSessionId = null,
                    cwd = null,
                    goal = null,
                    todos = emptyList(),
                    selection = null,
                    agentAvailable = false,
                )
            }
        }.filterNot { it.id in subagentSessionIds || isSessionArchived(it.id, _archivedSessionIds.value) }
    }

    // ---- 会话事件流 ----

    fun chatState(id: String): StateFlow<ChatUiState> {
        val flow = chatStates.computeIfAbsent(id) {
            MutableStateFlow(ChatReducer.initial(id))
        }
        val mine = _pending.value.filter { it.sessionId == id }
        if (mine.isNotEmpty()) flow.update { it.copy(pending = mine) }
        return flow
    }

    /** 打开会话：启动 $events（一次）+ session/follow（幂等，重复调用不叠加订阅）。 */
    suspend fun openSession(id: String) {
        ensureEvents()
        val row = _sessions.value.firstOrNull { it.id == id }
        if (row != null) {
            updateChat(id) {
                it.copy(
                    title = row.title ?: it.title,
                    goal = row.goal ?: it.goal,
                    todos = if (row.todos.isNotEmpty()) row.todos else it.todos,
                    selection = row.selection ?: it.selection,
                    running = row.running,
                    cwd = row.cwd ?: it.cwd,
                )
            }
        }
        // 先读本地缓存并渲染：进程重启/断网时也能立即看到已拉取的历史（SPEC AC1）
        val history = ensureHistory(id)
        if (history != null) {
            renderHistory(id)
            synchronized(history) {
                if (history.events.isNotEmpty()) minimumSeqs[id] = history.events.firstKey()
                if (history.cursor >= 0) cursors[id] = history.cursor
            }
        }
        if (followers.containsKey(id) || !startedSessions.add(id)) return
        val args = JSONObject().put(
            "request",
            JSONObject()
                .put("address", JSONObject().put("kind", "session").put("sessionId", id))
                .put("assistantStream", true),
        )
        val pump = StreamPump(
            api = api,
            endpoint = "session/follow",
            args = args,
            onItem = { value -> handleFollow(id, value) },
            onState = { active ->
                if (!active) {
                    // 网络抖动仅记录，不打断已有内容
                    updateChat(id) { it.copy(error = it.error) }
                }
            },
        )
        followers[id] = pump
        pump.start()
        // 打开会话后拉一次投影（排队消息/权限/指令），并启动运行期队列轮询
        runCatching { refreshQueue(id) }
        runCatching { refreshPermission(id) }
        runCatching { commands(id) }
        ensureQueuePolling(id)
    }

    /**
     * 释放会话 follow 流（非挂起，供 ChatViewModel.onCleared / DisposableEffect 同步调用）。
     * 幂等：重复调用、未打开过的会话都安全；不影响已缓存的 chatState（重进可立即显示）。
     * 有本地缓存时把该会话的增量历史落盘（异步），随后释放内存索引。
     */
    fun releaseSession(id: String) {
        val history = histories.remove(id)
        history?.saveJob?.cancel()
        stopSessionStreams(id)
        if (history != null) {
            val snapshot = takeHistorySnapshot(history)
            val cacheStore = cache
            if (cacheStore != null) {
                scope.launch(Dispatchers.IO) { runCatching { cacheStore.save(snapshot) } }
            }
        }
    }

    /** 关闭会话：释放流并把缓存**同步**落盘（供离开聊天页/单测断言使用）。 */
    suspend fun closeSession(id: String) {
        val history = histories.remove(id)
        history?.saveJob?.cancel()
        stopSessionStreams(id)
        if (history != null) {
            val snapshot = takeHistorySnapshot(history)
            val cacheStore = cache
            if (cacheStore != null) {
                withContext(Dispatchers.IO) { runCatching { cacheStore.save(snapshot) } }
            }
        }
    }

    private fun stopSessionStreams(id: String) {
        startedSessions.remove(id)
        followers.remove(id)?.stop()
        stopQueuePolling(id)
        cursors.remove(id)
        minimumSeqs.remove(id)
    }

    /** 测试/诊断：当前活跃的 session/follow 流数量（审查 P1：关闭后必须为 0）。 */
    internal fun activeFollowCount(): Int = followers.size

    /** 测试/诊断：$events 泵是否已创建。 */
    internal fun eventsStreamOpen(): Boolean = eventsGate.peek() != null

    /** 向上翻页（session/page；throughSeq 用 follow snapshot 的 cursor / 本地缓存的 cursor）。 */
    suspend fun loadOlder(id: String) {
        val state = chatState(id).value
        if (!state.hasMore || state.loadingOlder) return
        val history = histories[id]
        if (history != null) {
            loadOlderCached(id, history)
            return
        }
        val cursor = cursors[id] ?: return
        updateChat(id) { it.copy(loadingOlder = true) }
        try {
            val request = JSONObject()
                .put("address", JSONObject().put("kind", "session").put("sessionId", id))
                .put("throughSeq", cursor)
                .put("maxMessages", 30)
            minimumSeqs[id]?.let { request.put("beforeSeq", it) }
            val value = api.rpc("session/page", JSONObject().put("request", request))
            val records = value.arrOrNull("records")
            updateChat(id) {
                ChatReducer.prependRecords(it, records, value.boolOr("hasMore", false))
            }
        } catch (e: Exception) {
            updateChat(id) { it.copy(loadingOlder = false, error = friendly(e)) }
        }
    }

    /**
     * 有本地历史索引时的向上翻页：以本地最小 seq 为 `beforeSeq` 只拉更早的记录，
     * 合并进索引后重放并写回缓存（SPEC AC4）。
     */
    private suspend fun loadOlderCached(id: String, history: SessionHistory) {
        val cursor = cursors[id] ?: history.cursor.takeIf { it >= 0 } ?: return
        val before = synchronized(history) { if (history.events.isEmpty()) 0L else history.events.firstKey() }
        if (before <= 0L) {
            updateChat(id) { it.copy(hasMore = false, loadingOlder = false) }
            return
        }
        updateChat(id) { it.copy(loadingOlder = true) }
        try {
            val request = JSONObject()
                .put("address", JSONObject().put("kind", "session").put("sessionId", id))
                .put("throughSeq", cursor)
                .put("beforeSeq", before)
                .put("maxMessages", 30)
            val value = api.rpc("session/page", JSONObject().put("request", request))
            val records = value.arrOrNull("records")
            synchronized(history) {
                mergeRecordsLocked(history, records)
                // 请求的是 beforeSeq 之前：这里返回的 hasMore 即「还有更早」的权威值
                history.hasMoreOlder = value.boolOr("hasMore", false)
            }
            renderHistory(id)
            scheduleCacheSave(id)
        } catch (e: Exception) {
            updateChat(id) { it.copy(loadingOlder = false, error = friendly(e)) }
        }
    }

    // ---- 发送 / 停止 / 回答 ----

    suspend fun send(id: String, text: String, images: List<String> = emptyList(), steer: Boolean = false) {
        val trimmed = text.trim()
        // 斜杠指令：命中 commands 缓存时走 commands/execute（不发给模型）；
        // 执行失败按上游语义回退为普通消息（整行当文本发送）。
        if (images.isEmpty() && trimmed.startsWith("/")) {
            val cached = chatState(id).value.commands
            val available = if (cached.isEmpty()) {
                runCatching { commands(id) }.getOrDefault(emptyList())
            } else {
                cached
            }
            if (isKnownCommand(trimmed, available) && runCommand(id, trimmed)) {
                return
            }
        }
        val content = JSONArray()
        if (text.isNotEmpty()) {
            content.put(JSONObject().put("type", "text").put("text", text))
        }
        for (image in images) {
            decodeDataUrl(image)?.let { content.put(it) }
        }
        if (content.length() == 0) return
        val request = JSONObject()
            .put("requestId", UUID.randomUUID().toString())
            .put("sessionId", id)
            .put("mode", if (steer) "steer" else "queue")
            .put("content", content)
        api.rpc("session/prompt", JSONObject().put("request", request))
        // queue 模式发送后刷新排队列表（steer 插队不排队）
        if (!steer) runCatching { refreshQueue(id) }
    }

    // ---- 排队消息 / 权限 / 斜杠指令 ----

    /** 刷新会话排队消息（session/projections → inbox.next-turn + next-step）。 */
    suspend fun refreshQueue(sessionId: String) {
        val values = fetchProjectionValues(sessionId) ?: return
        val queued = Json.parseQueuedMessages(values)
        updateChat(sessionId) { it.copy(queued = queued) }
        // 同一份投影顺带更新权限，省一次 RPC
        updatePermissionFromValues(sessionId, values)
    }

    /** 刷新会话权限（projections.permissions.currentValue + 进程级预设目录缓存）。 */
    suspend fun refreshPermission(sessionId: String) {
        val values = fetchProjectionValues(sessionId) ?: return
        updatePermissionFromValues(sessionId, values)
    }

    /** 加载斜杠指令列表（commands/list，value 为数组）并缓存到 chatState。 */
    suspend fun commands(sessionId: String): List<CommandInfo> {
        return try {
            val value = api.rpcArray("commands/list", JSONObject().put("agentId", sessionId))
            val list = Json.parseCommands(value)
            updateChat(sessionId) { it.copy(commands = list) }
            list
        } catch (_: Exception) {
            chatState(sessionId).value.commands
        }
    }

    /**
     * 执行一条斜杠指令（commands/execute）。返回是否作为命令成功执行；
     * 失败（ok=false / executed=false / 网络错误）返回 false，由 send 回退普通消息。
     */
    suspend fun runCommand(sessionId: String, line: String): Boolean {
        return try {
            val value = api.rpc(
                "commands/execute",
                JSONObject()
                    .put("agentId", sessionId)
                    .put("line", line)
                    .put("submittedAttachments", JSONArray()),
            )
            val executed = if (value.has("executed")) value.boolOr("executed", false) else true
            if (executed) {
                // 指令可能改变权限/队列（如 /permission、/compact）：后台刷新
                scope.launch {
                    runCatching { refreshPermission(sessionId) }
                    runCatching { refreshQueue(sessionId) }
                }
            }
            executed
        } catch (_: Exception) {
            false
        }
    }

    /** 把一条排队消息改为「插队」（立即执行）：session/updateQueue action={kind:'steer'}。 */
    suspend fun steerQueued(sessionId: String, itemId: String): Boolean {
        return updateQueue(sessionId, itemId, JSONObject().put("kind", "steer"))
    }

    /** 从队列删除一条排队消息：session/updateQueue action={kind:'remove'}。 */
    suspend fun removeQueued(sessionId: String, itemId: String): Boolean {
        return updateQueue(sessionId, itemId, JSONObject().put("kind", "remove"))
    }

    private suspend fun updateQueue(sessionId: String, itemId: String, action: JSONObject): Boolean {
        return try {
            api.rpc(
                "session/updateQueue",
                JSONObject().put(
                    "request",
                    JSONObject()
                        .put("sessionId", sessionId)
                        .put("itemId", itemId)
                        .put("action", action),
                ),
            )
            // 成功后刷新队列；刷新失败保持旧队列（不把操作判为失败）
            runCatching { refreshQueue(sessionId) }
            true
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun fetchProjectionValues(sessionId: String): JSONObject? {
        return try {
            val value = api.rpc(
                "session/projections",
                JSONObject().put("request", JSONObject().put("sessionId", sessionId)),
            )
            val values = value.projectionValues()
            values.takeIf { it.length() > 0 }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun updatePermissionFromValues(sessionId: String, values: JSONObject) {
        val catalog = ensurePermissionCatalog()
        val permission = Json.parsePermissionState(values, catalog)
        if (permission != null) updateChat(sessionId) { it.copy(permission = permission) }
    }

    private suspend fun ensurePermissionCatalog(): JSONObject? {
        permissionCatalog.value?.let { return it }
        return permissionCatalogMutex.withLock {
            permissionCatalog.value?.let { return@withLock it }
            val fetched = runCatching {
                api.rpc("permissionPresets/catalog", JSONObject())
            }.getOrNull()
            if (fetched != null) permissionCatalog.value = fetched
            fetched
        }
    }

    private fun isKnownCommand(line: String, commands: List<CommandInfo>): Boolean {
        val token = line.removePrefix("/").trim().substringBefore(' ').substringBefore('\n')
        if (token.isEmpty()) return false
        return commands.any { it.name.equals(token, ignoreCase = true) }
    }

    private fun ensureQueuePolling(sessionId: String) {
        if (queuePollers.containsKey(sessionId)) return
        val job = scope.launch {
            while (isActive) {
                delay(QUEUE_POLL_INTERVAL_MS)
                if (!startedSessions.contains(sessionId)) break
                if (chatState(sessionId).value.running) {
                    runCatching { refreshQueue(sessionId) }
                }
            }
        }
        queuePollers[sessionId] = job
    }

    private fun stopQueuePolling(sessionId: String) {
        queuePollers.remove(sessionId)?.cancel()
    }

    suspend fun cancel(id: String) {
        api.rpc("session/cancel", JSONObject().put("request", JSONObject().put("sessionId", id)))
    }

    suspend fun answer(eventId: String, payload: JSONObject): Boolean {
        return try {
            val accepted = api.respond(eventId, payload)
            removePending(eventId)
            accepted
        } catch (_: Exception) {
            false
        }
    }

    // ---- 目标（goals/*，需要 goal.id + revision） ----

    suspend fun goalPause(sessionId: String): Boolean = goalAction(sessionId, "pause", "paused")

    suspend fun goalResume(sessionId: String): Boolean = goalAction(sessionId, "resume", "active")

    suspend fun goalComplete(sessionId: String): Boolean = goalAction(sessionId, "complete", "complete")

    /**
     * 手动关闭目标卡片（按 goal.id 记住）：只影响 UI 展示，不改上游目标状态；
     * 目标完成时卡片刻由 [shouldShowGoalCard] 自动隐藏，新目标（不同 id）会重新展示。
     */
    fun dismissGoal(sessionId: String) {
        updateChat(sessionId) { it.copy(dismissedGoalId = it.goal?.id) }
    }

    private suspend fun goalAction(sessionId: String, verb: String, phase: String): Boolean {
        val goal = chatState(sessionId).value.goal ?: return false
        return try {
            api.rpc(
                "goals/$verb",
                JSONObject()
                    .put("agentId", sessionId)
                    .put("ref", JSONObject().put("id", goal.id).put("revision", goal.revision)),
            )
            updateChat(sessionId) {
                it.copy(goal = goal.copy(phase = phase))
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    // ---- 模型 / 分支 ----

    suspend fun setModel(id: String, selection: ModelSelection) {
        val request = JSONObject()
            .put("sessionId", id)
            .put("provider", selection.provider)
            .put("model", selection.model)
        selection.reasoningEffort?.let { request.put("reasoningEffort", it) }
        api.rpc("session/selectModel", JSONObject().put("request", request))
        updateChat(id) { it.copy(selection = selection) }
        updateRow(id) { it.copy(selection = selection) }
    }

    suspend fun fork(id: String, atSeq: Long? = null): String? {
        return try {
            val request = JSONObject().put("sessionId", id)
            atSeq?.let { request.put("atSeq", it) }
            val value = api.rpc("session/fork", JSONObject().put("request", request))
            val newId = value.strOrNull("sessionId") ?: value.strOrNull("id")
            runCatching { refreshSessionsOnly() }
            newId
        } catch (_: Exception) {
            null
        }
    }

    /** 退出登录/切换服务器时停止所有流并清空内存状态（先把对话历史缓存落盘）。 */
    fun stop() {
        val cacheStore = cache
        for (history in histories.values) {
            history.saveJob?.cancel()
            if (cacheStore != null) {
                val snapshot = takeHistorySnapshot(history)
                scope.launch(Dispatchers.IO) { runCatching { cacheStore.save(snapshot) } }
            }
        }
        histories.clear()
        eventsGate.peek()?.stop()
        eventsGate.clear()
        workspaceGate.peek()?.stop()
        workspaceGate.clear()
        workspaceSnapshot.value = WorkspaceSnapshot()
        _workspaceInfos.value = emptyList()
        _archivedSessionIds.value = emptySet()
        startedSessions.clear()
        for (pump in followers.values) pump.stop()
        followers.clear()
        for (job in queuePollers.values) job.cancel()
        queuePollers.clear()
        cursors.clear()
        minimumSeqs.clear()
        subagentSessionIds.clear()
        applySessionRows(emptyList())
        _pending.value = emptyList()
        _modelCatalog.value = emptyList()
        _connection.value = ConnState(false, null, null)
        chatStates.clear()
    }

    // ---- $events ----

    private fun ensureEvents() {
        // 并发调用只创建一条 $events 流；重复调用是幂等的（审查 P2）
        eventsGate.get()
    }

    private fun createEventsPump(): StreamPump {
        val pump = StreamPump(
            api = api,
            endpoint = "\$events",
            args = JSONObject(),
            onItem = { value -> handleEvents(value) },
            onState = { active ->
                _connection.update {
                    it.copy(
                        online = active,
                        server = api.currentServer,
                        error = if (active) null else it.error,
                    )
                }
            },
            onReset = {
                // 重连后 pending 基线由上游 waterfall 重放，先清空避免残留
                _pending.value = emptyList()
                syncPendingToChats()
            },
        )
        pump.start()
        return pump
    }

    private fun handleEvents(value: JSONObject) {
        when (value.strOrNull("type")) {
            "ready" -> {
                _connection.value = ConnState(true, api.currentServer, null)
            }

            "waterfall" -> {
                Json.parseWaterfall(value)?.let { addPending(it) }
            }

            "cancel" -> {
                value.strOrNull("eventId")?.let { removePending(it) }
            }

            "emit" -> handleEmit(value.strOrNull("event") ?: "", value.arrOrNull("args"))

            "error" -> {
                _connection.update {
                    it.copy(
                        online = false,
                        error = value.objOrNull("error")?.strOrNull("message") ?: "事件流错误",
                    )
                }
            }
        }
    }

    private fun handleEmit(event: String, args: JSONArray?) {
        val id = args?.optString(0, "") ?: ""
        when (event) {
            "api-session/status" -> {
                val running = args?.optBoolean(1, false) ?: false
                updateRow(id) { it.copy(running = running) }
                updateChat(id) { it.copy(running = running) }
            }

            "api-session/added" -> {
                val summary = args?.optJSONObject(0)
                if (summary != null) {
                    Json.parseSessionRow(summary)?.let { upsertRow(it) }
                } else {
                    scope.launch { refreshSessionsOnly() }
                }
            }

            "api-session/removed" -> {
                updateSessions { rows -> rows.filterNot { it.id == id } }
                startedSessions.remove(id)
                followers.remove(id)?.stop()
            }

            "api-session/activity" -> {
                val at = args?.optLong(1, 0L) ?: 0L
                if (at > 0) {
                    updateRow(id) { it.copy(updatedAt = at) }
                    resortSessions()
                }
            }

            "api-session/error" -> {
                val message = args?.optString(1, "") ?: ""
                if (message.isNotEmpty()) updateChat(id) { it.copy(error = message) }
            }
        }
    }

    // ---- workspace/follow（工作区注册表 + 归档集合） ----

    private fun ensureWorkspaceStream() {
        workspaceGate.get()
    }

    private fun createWorkspacePump(): StreamPump {
        val pump = StreamPump(
            api = api,
            endpoint = "workspace/follow",
            args = JSONObject(),
            onItem = { value -> handleWorkspaceFrame(value) },
            onState = { },
            // 重连后上游会重新发 baseline（完整快照），无需额外清理
            onReset = { },
        )
        pump.start()
        return pump
    }

    private fun handleWorkspaceFrame(frame: JSONObject) {
        val next = applyWorkspaceFrame(workspaceSnapshot.value, frame) ?: return
        workspaceSnapshot.value = next
        _workspaceInfos.value = next.workspaces
        if (_archivedSessionIds.value != next.archivedSessionIds) {
            _archivedSessionIds.value = next.archivedSessionIds
            rebuildSessionViews()
        }
    }

    /** 更新归档集合并重建列表视图（internal 供单测注入）。 */
    internal fun applyArchivedSessionIds(ids: Set<String>) {
        workspaceSnapshot.update { it.copy(archivedSessionIds = ids) }
        _archivedSessionIds.value = ids
        rebuildSessionViews()
    }

    // ---- session/follow ----

    private fun handleFollow(sessionId: String, value: JSONObject) {
        when (value.strOrNull("type")) {
            "snapshot" -> {
                val cursor = value.longOr("cursor", 0L)
                cursors[sessionId] = cursor
                val history = histories[sessionId]
                if (history != null) {
                    // 有本地历史：按 seq 合并快照（不整屏重拉），再重放缓存 + 快照
                    mergeSnapshotLocked(history, value)
                    // 快照路径不保留旧流式项：下面用快照基线重新建立（避免文本重复累积）
                    renderHistory(sessionId, keepStreaming = false)
                    updateChat(sessionId) { ChatReducer.applyAssistantStreamBaseline(it, value) }
                    synchronized(history) {
                        if (history.events.isNotEmpty()) minimumSeqs[sessionId] = history.events.firstKey()
                    }
                    val title = chatState(sessionId).value.title
                    if (title.isNotEmpty()) updateRow(sessionId) { it.copy(title = title) }
                    // 索引内部若有缺失 seq（长时间未打开/补齐超限），只补缺失段（有界，可跨次继续）
                    if (synchronized(history) { firstGapLocked(history) } != null) {
                        scope.launch { fillInternalGaps(sessionId, history, cursor) }
                    }
                    scheduleCacheSave(sessionId)
                } else {
                    var minSeq = cursor
                    val records = value.arrOrNull("records")
                    if (records != null) {
                        for (i in 0 until records.length()) {
                            val seq = records.optJSONObject(i)?.objOrNull("event")?.eventSeq() ?: -1L
                            if (seq >= 0 && (minSeq == cursor || seq < minSeq)) minSeq = seq
                        }
                    }
                    minimumSeqs[sessionId] = minSeq
                    updateChat(sessionId) { ChatReducer.applySnapshot(it, value) }
                    val title = chatState(sessionId).value.title
                    if (title.isNotEmpty()) updateRow(sessionId) { it.copy(title = title) }
                }
                // 快照后刷新排队消息（与事件流互补）
                scope.launch { runCatching { refreshQueue(sessionId) } }
            }

            "event" -> {
                val event = value.objOrNull("event") ?: return
                val seq = event.eventSeq()
                if (seq >= 0) {
                    minimumSeqs.merge(sessionId, seq) { a, b -> minOf(a, b) }
                }
                // 本地历史索引先行，再更新 UI：避免 renderHistory 读到落后于 UI 的索引（审查 P1 交错）
                histories[sessionId]?.let { history -> storeEvent(history, event) }
                updateChat(sessionId) { ChatReducer.applyEvent(it, event) }
                when (event.eventType()) {
                    "session/title" -> event.eventData().strOrNull("title")?.let { title ->
                        updateRow(sessionId) { it.copy(title = title) }
                    }

                    "turn/start" -> updateRow(sessionId) { it.copy(running = true) }

                    "turn/end" -> updateRow(sessionId) {
                        it.copy(running = false, updatedAt = System.currentTimeMillis())
                    }

                    "goal/change" -> {
                        val goal = chatState(sessionId).value.goal
                        updateRow(sessionId) { it.copy(goal = goal) }
                    }

                    "agent/inbox/spliced" -> {
                        // inbox 变更（排队/插队/消费）：立即刷新排队消息
                        scope.launch { runCatching { refreshQueue(sessionId) } }
                    }
                }
            }

            "assistant-stream" -> {
                value.objOrNull("frame")?.let { frame ->
                    updateChat(sessionId) { ChatReducer.applyAssistantStream(it, frame) }
                }
            }
        }
    }

    // ---- 对话历史本地缓存（SPEC `.ai/chat-history-cache/SPEC.md`） ----

    /** 加载（每个打开周期一次）某会话的本地历史索引；缓存未装配时返回 null（旧行为）。 */
    private suspend fun ensureHistory(sessionId: String): SessionHistory? {
        val cacheStore = cache ?: return null
        histories[sessionId]?.let { return it }
        val serverKey = ChatHistoryCache.serverKey(api.currentServer ?: "")
        val loaded = withContext(Dispatchers.IO) {
            runCatching { cacheStore.load(serverKey, sessionId) }.getOrNull()
        }
        val history = SessionHistory(sessionId, serverKey)
        if (loaded != null) {
            for (event in loaded.events) {
                val seq = event.eventSeq()
                if (seq >= 0) history.events[seq] = event
            }
            history.projections = loaded.projections
            history.cwd = loaded.cwd
            history.hasMoreOlder = loaded.hasMoreOlder
            history.cursor = loaded.cursor
        }
        return histories.putIfAbsent(sessionId, history) ?: history
    }

    /**
     * 用内存索引重放当前会话历史（缓存/快照/翻页/缺口补齐后都走这里）。
     *
     * 读索引与写 UI 状态放在同一把会话锁内：否则 StreamPump 的实时事件可能在两步之间到达并被
     * 本次重放覆盖（审查 P1）。[keepStreaming] 为 true 时保留正在流式输出的助手项——该帧不落盘，
     * 翻页/缺口补齐不能把它抹掉。
     */
    private fun renderHistory(sessionId: String, keepStreaming: Boolean = true) {
        val history = histories[sessionId] ?: return
        synchronized(history) {
            val first = if (history.events.isEmpty()) -1L else history.events.firstKey()
            val view = HistoryView(
                events = history.events.values.toList(),
                projections = history.projections,
                cwd = history.cwd,
                hasMore = history.hasMoreOlder && first > 0,
            )
            updateChat(sessionId) {
                ChatReducer.replayHistory(
                    it, view.events, view.projections, view.cwd, view.hasMore, keepStreaming,
                )
            }
        }
    }

    /** 实时 durable 事件入索引并去抖落盘；流式增量帧（assistant-stream）不缓存。 */
    private fun storeEvent(history: SessionHistory, event: JSONObject) {
        val seq = event.eventSeq()
        if (seq < 0) return
        synchronized(history) {
            history.events[seq] = event
            if (seq > history.cursor) history.cursor = seq
        }
        scheduleCacheSave(history.sessionId)
    }

    /** 把 follow opening snapshot 合并进索引（按 seq 去重并刷新投影/cwd）。内存索引不做条数裁剪。 */
    private fun mergeSnapshotLocked(history: SessionHistory, snapshot: JSONObject) {
        synchronized(history) {
            val records = snapshot.arrOrNull("records")
            if (records != null) {
                for (i in 0 until records.length()) {
                    val record = records.optJSONObject(i) ?: continue
                    val event = record.objOrNull("event")
                        ?: record.takeIf { it.has("type") && !it.has("event") } ?: continue
                    val seq = event.eventSeq()
                    if (seq < 0) continue
                    history.events[seq] = event
                }
            }
            val cursor = snapshot.longOr("cursor", 0L)
            if (cursor > history.cursor) history.cursor = cursor
            snapshot.objOrNull("projections")?.projectionValues()?.let { values ->
                pruneProjections(values)?.let { history.projections = it }
            }
            snapshot.objOrNull("header")?.strOrNull("cwd")?.let { history.cwd = it }
            val mergedMin = if (history.events.isEmpty()) -1L else history.events.firstKey()
            history.hasMoreOlder = mergedMin > 0 && (snapshot.boolOr("hasMore", false) || history.hasMoreOlder)
        }
    }

    /** 把 session/page 返回的 records 合并进索引（调用方需持有 history 锁）。 */
    private fun mergeRecordsLocked(history: SessionHistory, records: JSONArray?) {
        if (records == null) return
        for (i in 0 until records.length()) {
            val record = records.optJSONObject(i) ?: continue
            val event = record.objOrNull("event")
                ?: record.takeIf { it.has("type") && !it.has("event") } ?: continue
            val seq = event.eventSeq()
            if (seq < 0) continue
            history.events[seq] = event
        }
    }

    /** 返回索引中第一处缺失 seq 区间（区间内 seq 全缺，含端点）；无缺口返回 null。 */
    private fun firstGapLocked(history: SessionHistory): Pair<Long, Long>? {
        var previous: Long? = null
        for (seq in history.events.keys) {
            val prev = previous
            if (prev != null && seq > prev + 1) return (prev + 1) to (seq - 1)
            previous = seq
        }
        return null
    }

    /**
     * 补齐索引内部的缺失 seq（SPEC AC3）：从缺口右端向左按 [GAP_FILL_PAGE_SIZE] 拉取，
     * 每轮重新检测缺口，最多 [GAP_FILL_MAX_PAGES] 页/次；补齐不足时保留缺口，
     * 下次快照/进入会继续补（不会永久静默断层）。网络失败静默放弃。
     */
    private suspend fun fillInternalGaps(sessionId: String, history: SessionHistory, throughSeq: Long) {
        var pages = 0
        while (pages < GAP_FILL_MAX_PAGES) {
            val gap = synchronized(history) { firstGapLocked(history) } ?: break
            // beforeSeq 是开区间：用「缺口右侧第一个已存在 seq」作为上界
            val request = JSONObject()
                .put("address", JSONObject().put("kind", "session").put("sessionId", sessionId))
                .put("throughSeq", throughSeq)
                .put("beforeSeq", gap.second + 1)
                .put("maxMessages", GAP_FILL_PAGE_SIZE)
            val page = try {
                api.rpc("session/page", JSONObject().put("request", request))
            } catch (_: Exception) {
                break
            }
            val records = page.arrOrNull("records")
            if (records == null || records.length() == 0) break
            synchronized(history) { mergeRecordsLocked(history, records) }
            pages++
        }
        if (pages > 0) {
            renderHistory(sessionId)
            scheduleCacheSave(sessionId)
        }
    }

    /**
     * 合并落盘（至多每 [CACHE_SAVE_DEBOUNCE_MS] 写一次，**不重置**已排队的写）：
     * 持续有事件时也不会整轮不落盘，进程被杀最多丢 0.8s 增量。
     */
    private fun scheduleCacheSave(sessionId: String) {
        val history = histories[sessionId] ?: return
        if (cache == null) return
        if (history.saveJob?.isActive == true) return
        history.saveJob = scope.launch {
            delay(CACHE_SAVE_DEBOUNCE_MS)
            synchronized(history) { history.saveJob = null }
            saveHistory(history)
        }
    }

    private suspend fun saveHistory(history: SessionHistory) {
        val cacheStore = cache ?: return
        val snapshot = takeHistorySnapshot(history)
        withContext(Dispatchers.IO) { runCatching { cacheStore.save(snapshot) } }
    }

    /**
     * 生成待落盘快照：**只在落盘时**裁剪到每会话 [CACHE_MAX_EVENTS] 条（保留最新一段）。
     * 内存/UI 索引不裁剪——否则翻页刚拉到的更早事件会被立刻裁掉，界面无进展且已看历史消失（审查 P0）。
     */
    private fun takeHistorySnapshot(history: SessionHistory): ChatHistoryCache.CachedHistory =
        synchronized(history) {
            val all = history.events.values.toList()
            val events = if (all.size > CACHE_MAX_EVENTS) {
                all.subList(all.size - CACHE_MAX_EVENTS, all.size)
            } else {
                all
            }
            ChatHistoryCache.CachedHistory(
                sessionId = history.sessionId,
                serverKey = history.serverKey,
                events = events,
                projections = history.projections,
                cwd = history.cwd,
                hasMoreOlder = history.hasMoreOlder || all.size > events.size,
                cursor = history.cursor,
                updatedAt = System.currentTimeMillis(),
            )
        }

    /** 只保留 reducer 重放需要的投影字段，减小缓存文件。 */
    private fun pruneProjections(values: JSONObject): JSONObject? {
        val pruned = JSONObject()
        for (key in PROJECTION_KEYS) if (values.has(key)) pruned.put(key, values.get(key))
        return pruned.takeIf { it.length() > 0 }
    }

    /** 测试/诊断：某会话当前索引里的事件数。 */
    internal fun cachedEventCount(sessionId: String): Int =
        histories[sessionId]?.let { synchronized(it) { it.events.size } } ?: 0

    /**
     * 清除全部本地对话缓存（设置页「清除对话缓存」）：先丢弃内存索引并取消待写任务，
     * 再删文件——否则已打开会话的后续 flush 会把文件写回来（审查 P2）。
     */
    suspend fun clearChatCache() {
        for (history in histories.values) history.saveJob?.cancel()
        histories.clear()
        val cacheStore = cache ?: return
        withContext(Dispatchers.IO) { runCatching { cacheStore.clearAll() } }
    }

    /** 测试/诊断：把某会话缓存立即落盘（不等待去抖）。 */
    internal suspend fun flushChatCache(sessionId: String) {
        val history = histories[sessionId] ?: return
        history.saveJob?.cancel()
        synchronized(history) { history.saveJob = null }
        saveHistory(history)
    }

    // ---- pending ----

    private fun addPending(request: PendingRequest) {
        _pending.update { list ->
            (list.filterNot { it.eventId == request.eventId } + request).sortedBy { it.at }
        }
        syncPendingToChats()
    }

    private fun removePending(eventId: String) {
        _pending.update { list -> list.filterNot { it.eventId == eventId } }
        syncPendingToChats()
    }

    private fun syncPendingToChats() {
        val all = _pending.value
        for ((id, flow) in chatStates) {
            val mine = all.filter { it.sessionId == id }
            flow.update { it.copy(pending = mine) }
        }
    }

    // ---- 内部工具 ----

    private fun updateChat(id: String, transform: (ChatUiState) -> ChatUiState) {
        chatStates.computeIfAbsent(id) { MutableStateFlow(ChatReducer.initial(id)) }
            .update(transform)
    }

    /** 选择工作区（null = 全部）；选择立即反映到 [filteredSessions]。 */
    fun selectWorkspace(path: String?) {
        _selectedWorkspace.value = path?.let { normalizeWorkspacePath(it) }?.takeIf { it.isNotEmpty() }
        rebuildWorkspaceViews()
    }

    /**
     * 统一会话写入入口：更新 sessions 并同步重建 workspaces / filteredSessions
     * （internal 供 JVM 单测注入会话，refresh 也走这里）。
     */
    internal fun applySessionRows(rows: List<SessionRow>) {
        // 子 Agent 会话不是人类对话：先登记 id（供搜索过滤），再从所有列表视图中排除。
        rows.forEach { row -> if (row.isSubagent) subagentSessionIds.add(row.id) }
        allSessions = rows.filterNot { it.isSubagent }
        rebuildSessionViews()
    }

    /** 由 allSessions + 归档集合重建 sessions / workspaces / filteredSessions。 */
    private fun rebuildSessionViews() {
        val archived = _archivedSessionIds.value
        _sessions.value = allSessions.filterNot { it.id in archived }.sortedByDescending { it.updatedAt }
        rebuildWorkspaceViews()
    }

    private fun updateSessions(transform: (List<SessionRow>) -> List<SessionRow>) {
        applySessionRows(transform(allSessions))
    }

    /** 从当前 sessions 重建工作区列表与筛选结果；所选工作区消失时回退「全部」。 */
    private fun rebuildWorkspaceViews() {
        val rows = _sessions.value
        _workspaces.value = buildWorkspaces(rows)
        val selected = _selectedWorkspace.value
        if (selected != null && _workspaces.value.none { it.path == selected }) {
            _selectedWorkspace.value = null
        }
        val effective = _selectedWorkspace.value
        _filteredSessions.value = if (effective == null) {
            rows
        } else {
            rows.filter { normalizeWorkspacePath(it.cwd) == effective }
        }
    }

    private fun updateRow(id: String, transform: (SessionRow) -> SessionRow) {
        allSessions = allSessions.map { row -> if (row.id == id) transform(row) else row }
        rebuildSessionViews()
    }

    private fun upsertRow(row: SessionRow) {
        applySessionRows(allSessions.filterNot { it.id == row.id } + row)
    }

    private fun resortSessions() {
        rebuildSessionViews()
    }

    private fun describeFailure(e: Exception): String {
        val type = e.javaClass.simpleName.takeIf { it.isNotBlank() } ?: "Exception"
        val message = e.message?.takeIf { it.isNotBlank() } ?: "未知错误"
        return "$type: $message"
    }

    private fun friendly(e: Exception): String = when (e) {
        is UnauthorizedException -> e.message ?: "登录已过期"
        is ApiException -> e.message ?: e.code
        else -> e.message ?: "操作失败"
    }

    private companion object {
        const val QUEUE_POLL_INTERVAL_MS = 2_000L

        /** 每会话**落盘**事件数上限（内存/UI 索引不裁剪，翻页仍可看到更早历史）。 */
        const val CACHE_MAX_EVENTS = 500

        /** 单会话缓存落盘去抖（毫秒）。 */
        const val CACHE_SAVE_DEBOUNCE_MS = 800L

        /** 索引缺口补齐上限（页数）与每页消息数；不足时保留缺口，下次进入继续补。 */
        const val GAP_FILL_MAX_PAGES = 10
        const val GAP_FILL_PAGE_SIZE = 100

        /** 缓存文件里保留的投影字段（reducer 重放用）。 */
        val PROJECTION_KEYS = listOf("title", "goal", "todos", "modelSelection")
    }

    private fun decodeDataUrl(url: String): JSONObject? {
        if (!url.startsWith("data:")) return null
        val comma = url.indexOf(',')
        if (comma <= 5) return null
        val header = url.substring(5, comma)
        val mediaType = header.substringBefore(';')
        val data = url.substring(comma + 1)
        if (mediaType.isEmpty() || data.isEmpty()) return null
        return JSONObject()
            .put("type", "image")
            .put("mediaType", mediaType)
            .put("data", data)
    }

    /** 打开会话期间的内存历史索引（seq → durable 事件，升序）。 */
    private class SessionHistory(val sessionId: String, val serverKey: String) {
        val events = TreeMap<Long, JSONObject>()
        var projections: JSONObject? = null
        var cwd: String? = null
        var hasMoreOlder: Boolean = false
        var cursor: Long = -1L
        var saveJob: Job? = null
    }

    /** 重放历史所需的一次性快照（避免在锁外读可变字段）。 */
    private data class HistoryView(
        val events: List<JSONObject>,
        val projections: JSONObject?,
        val cwd: String?,
        val hasMore: Boolean,
    )
}

/**
 * 线程安全单飞门闩：并发调用 [get] 只执行一次 [create]，且所有调用者拿到同一实例。
 * 用于保证 `$events` 泵在并发 refresh/openSession 下只创建一条流（独立审查 P2）。
 * `peek()` 用于停止时读取当前实例；`clear()` 用于退出登录/切换服务器后允许重建。
 */
internal class SingleFlightGate<T>(private val create: () -> T) {

    private val lock = Any()

    @Volatile
    private var value: T? = null

    fun get(): T = synchronized(lock) {
        value ?: create().also { value = it }
    }

    fun peek(): T? = value

    fun clear() {
        synchronized(lock) { value = null }
    }
}

// ---- 工作区聚合（纯函数，JVM 可测） ----

/** 归一化 cwd：去首尾空白与尾部 "/"（根目录保留 "/"）；空路径返回 ""。 */
internal fun normalizeWorkspacePath(cwd: String?): String {
    val raw = cwd?.trim().orEmpty()
    if (raw.isEmpty()) return ""
    return if (raw == "/") "/" else raw.trimEnd('/')
}

/** 工作区展示名：路径 basename（根目录用 "/"）。 */
internal fun workspaceName(path: String): String {
    if (path == "/") return "/"
    return path.substringAfterLast('/').ifEmpty { path }
}

/** 从会话行聚合工作区：cwd 去重计数、空 cwd 忽略、count 降序（同数按 name 升序）。 */
internal fun buildWorkspaces(rows: List<SessionRow>): List<WorkspaceRow> {
    val counts = LinkedHashMap<String, Int>()
    for (row in rows) {
        val path = normalizeWorkspacePath(row.cwd)
        if (path.isEmpty()) continue
        counts[path] = (counts[path] ?: 0) + 1
    }
    return counts.entries
        .map { WorkspaceRow(path = it.key, name = workspaceName(it.key), count = it.value) }
        .sortedWith(compareByDescending<WorkspaceRow> { it.count }.thenBy { it.name })
}
