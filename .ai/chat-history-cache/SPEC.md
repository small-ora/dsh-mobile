# SPEC v1 — 对话历史本地缓存 + 增量拉取（as-built 目标）

- 状态：**人已确认 3 个产品取舍**（2026-12-08）；实现开始后 AC 冻结（改 AC 需 SPEC v2 + 人确认）
- 级别：**L2**（跨 core 持久化 + reducer + UI；>3 文件；产品取舍已确认；不触鉴权/schema/部署）
- 分支：`feat/chat-history-cache`，基线 `BASE = 573fa35`（main / v0.1.14）

## 1. 背景与问题

App 的对话内容只存在内存（`SessionRepository.chatStates`）：进程被系统回收、App 重启、或换会话再回来，都要重新打开 `session/follow`，等待服务端 opening snapshot（默认只含最近 50 条），更早历史每次都要重新 `session/page` 翻页；断网时完全无法查看已看过的对话。

DSH 侧没有"从本地已有 seq 续传"的协议：`session/follow` 请求无 resume cursor，每次必回 opening snapshot（最近 `maxMessages` 条）；`session/page` 只能向更早方向翻页。因此"只拉没有的"必须在 App 侧完成：本地按 seq 建索引，快照/翻页结果与本地合并，只对缺口发请求。

## 2. 目标

1. 每个（服务器, 会话）在 App 私有目录持久化已拉取的**对话事件**（文本/思考/工具过程/目标/待办/标题等，即 `ChatReducer` 能归一化的 durable event），流式增量帧（assistant-stream）不落盘。
2. 进入会话：先渲染本地缓存（进程重启/断网也能立即看到历史），再开 `session/follow`，快照只做**增量合并**（本地更早历史保留），不整屏重拉。
3. 只拉缺失：快照与本地之间存在 seq 缺口时，用 `session/page` 有界补齐；向上翻页时从服务端拉取更早记录并写回缓存。
4. 容量受控：每会话最多 500 条事件、最多 60 个会话文件、总字节 ≤ 64MB，LRU（最早未访问）淘汰；文件损坏/版本不符自动丢弃不崩溃。
5. 设置页提供「清除对话缓存」（显示占用量，二次确认）。

## 3. 非目标（本版不做）

- 会话列表缓存（断网后列表仍为空，已缓存会话只能从本次运行中进入；后续 backlog）。
- 图片/附件离线缓存（图片仍按需联网；缓存只含事件 JSON 中的 `attachment` 引用，不缓存字节）。
- 跨设备/跨服务器同步、缓存导出、加密存储、缓存容量可调、缓存开关。
- 缓存 fork 生成的新会话（新 sessionId 从空缓存开始）。
- 离线角标/重试提示（保持现有错误条与「今天想聊点什么？」行为）。
- 网关/插件/协议改动；App 包名/签名/minSdk/targetSdk 不变。
- 退出登录/吊销设备时自动清缓存（用户可在设置页手动清；文档说明）。

## 4. 关键决策（人已确认）

| # | 决策 | 取值 |
| --- | --- | --- |
| D1 | 缓存范围 | 只缓存对话消息（事件），不含会话列表、不含图片字节 |
| D2 | 重新进入时的合并 | 保留本地更早历史 + 增量合并（服务端快照不清空本地），缺口自动补 |
| D3 | 容量与清理 | 每会话 500 条事件 / 最多 60 会话 / 总 ≤64MB，LRU；设置页「清除对话缓存」 |

实现细化（工程判断，非产品取舍）：
- 缓存键：`serverKey = f(api.currentServer 归一化地址)` + `sessionId`；不同服务器互不覆盖。
- 存储：JSON 文件（`filesDir/chat-history/<serverKey>/<sessionId>.json`），原子写（tmp + rename），全部文件 IO 在 `Dispatchers.IO`。
- 落盘去抖：单会话 800ms 合并写；`closeSession` / `stop()` 强制 flush。
- 内存态仅保留当前打开会话的历史（`releaseSession` 后释放）；`chatState` 仍按现有语义保留。
- 事件裁剪按 seq 从最旧开始；裁剪后 `hasMoreOlder=true`。

## 5. 验收标准（AC，逐条可验证）

| # | AC | 验证方式 |
| --- | --- | --- |
| AC1 | **先显示缓存**：同一会话第二次进入（含进程重启后）不白屏、不显示「今天想聊点什么？」，历史立即可见（服务端不可达时也可见） | JVM：`ChatHistoryRepositoryTest` 用空/挂起 follow 流的假 ApiClient 断言 `items` 来自缓存；真机：force-stop 后重进 |
| AC2 | **快照增量合并**：本地有 seq 1..3、服务端快照为 4..5 时，合并后 items=1..5，不重复、顺序正确；本地 `title/goal/todos/cwd` 不被空快照清掉 | JVM：`ChatHistoryMergeTest` + repository 测试（fake follow 帧） |
| AC3 | **缺口补齐**：本地 1..3、快照 10..12 时自动调 `session/page(beforeSeq=10, throughSeq=12)` 拉 4..9 并合并成 1..12；有界（最多 6 页） | JVM：断言 fake `session/page` 请求参数与最终 items |
| AC4 | **翻页写缓存**：`loadOlder` 以本地最小 seq 为 `beforeSeq` 拉更早记录，合并后写回缓存（再次进入仍可见） | JVM：断言请求参数 + 重新 load 缓存包含更早事件 |
| AC5 | **容量控制**：单会话事件 ≤500；会话文件 ≤60；总字节 ≤64MB，超限按文件最近修改时间（LRU）淘汰；损坏 JSON / 版本不符返回 null 并删除文件，不抛异常 | JVM：`ChatHistoryCacheTest`（注入小 limits/损坏文件/版本不符） |
| AC6 | **多服务器隔离**：不同 server base 下同 sessionId 缓存互不覆盖；切换服务器后不串历史 | JVM：两个 FakeApi.currentServer 分别保存/读取 |
| AC7 | **清理入口**：设置页显示「已缓存 N 个会话 · X MB」，确认后清空全部服务器的缓存文件并刷新占用量 | JVM：`clearAll` 后 stats 归零；真机 UI 冒烟（点按 + dump 断言 toast） |
| AC8 | **不改既有行为**：未命中缓存/无缓存（测试注入 null）时行为与原实现一致；流式增量不落盘；`npm run check && npm test` 不受影响；JVM 既有 194 例全绿 | 全量 JVM 单测 + 网关门禁 |
| AC9 | **交付门禁**：release APK 构建通过且 `scripts/verify-apk.sh` 通过（包名/minSdk/arm64/签名与历史一致）；真机安装后可覆盖升级 | `bash scripts/build-apk.sh` + `scripts/verify-apk.sh` + adb 安装输出 |

## 6. 契约

### 6.1 新增 `core/ChatHistoryCache.kt`（纯 JVM，无 Android 依赖）

```kotlin
class ChatHistoryCache(rootDir: java.io.File, limits: Limits = Limits()) {
    data class Limits(maxSessions: Int = 60, maxTotalBytes: Long = 64L shl 20, maxFileBytes: Long = 4L shl 20)
    data class CachedHistory(
        val sessionId: String, val serverKey: String,
        val events: List<org.json.JSONObject>,   // durable session 事件（seq 升序，仅 seq>=0）
        val projections: org.json.JSONObject?,   // 裁剪后的 snapshot.projections.values（title/goal/todos/modelSelection）
        val cwd: String?, val hasMoreOlder: Boolean, val cursor: Long, val updatedAt: Long,
    )
    data class Stats(val sessions: Int, val bytes: Long)
    fun load(serverKey: String, sessionId: String): CachedHistory?   // 阻塞 IO
    fun save(history: CachedHistory)                                  // 原子写 + 容量淘汰，阻塞 IO
    fun delete(serverKey: String, sessionId: String)
    fun clearAll()
    fun stats(): Stats
    companion object {
        const val FORMAT_VERSION = 1
        fun serverKey(base: String): String      // 文件系统安全、稳定、无碰撞（不同 base 不同 key）
        fun sessionFileName(sessionId: String): String
    }
}
```

### 6.2 `SessionRepository` 增量参数

`class SessionRepository(api: ApiClient, store: SettingsStore? = null, cache: ChatHistoryCache? = null)`：
新增可选参数，缓存为 null 时行为与 v0.1.14 完全一致（既有无参/两参构造单测不改）。

新增内部能力（internal，供单测）：
- `internal fun cachedEventCount(sessionId: String): Int`
- `internal suspend fun flushChatCache(sessionId: String)`（测试/生命周期用）

### 6.3 `ChatReducer` 新增纯函数

- `fun replayHistory(base: ChatUiState, events: List<JSONObject>, projections: JSONObject?, cwd: String?, hasMore: Boolean): ChatUiState`
  先应用投影（title/goal/todos/selection）与 cwd，再按 seq 升序重放事件；保留 base 的 pending/queued/permission/commands/error/dismissedGoalId；**不**注入流式占位。
- `fun applyAssistantStreamBaseline(state: ChatUiState, snapshot: JSONObject): ChatUiState`
  从快照恢复进行中的流式文本（与 `applySnapshot` 现有逻辑一致，抽出复用）。

### 6.4 UI / 文档

- `SettingsViewModel.UiState` 增加 `cacheSessions: Int`、`cacheBytes: Long`；新增 `clearChatCache()`。
- 设置页「存储」分组：`清除对话缓存`（副标题显示占用量）+ 确认对话框 + toast。
- 文档同步：`CHANGELOG.md`（未发布）、`README.md`、`docs/ARCHITECTURE.md`、`docs/interfaces.md`、`docs/SECURITY.md`、`docs/TESTING.md`。`docs/STATUS.md` 与根 `SPEC.md` 描述已发布 v0.1.14，发版时统一更新（本分支不动，验收包注明）。

## 7. 数据格式（v1）

```json
{
  "version": 1,
  "sessionId": "…",
  "serverKey": "…",
  "cursor": 123,
  "hasMoreOlder": true,
  "cwd": "/root/xxx",
  "updatedAt": 1765000000000,
  "projections": {"title": "…", "goal": {…}, "todos": […], "modelSelection": {…}},
  "events": [ {"type": "user/message", "seq": 1, "time": 1, "data": {…}}, … ]
}
```

## 8. 风险与缓解

| 风险 | 缓解 |
| --- | --- |
| 本地明文消息（隐私） | 应用私有目录（Android 沙盒）；文档 SECURITY 说明；设置页一键清除；不落图片字节 |
| 缓存/服务端分叉（fork、日志重写、会话删除） | 按 `seq` 合并去重；快照投影覆盖标题/目标；解析失败丢弃文件；跨服务器隔离 |
| 大文件 IO 卡 UI | 全部 `Dispatchers.IO` + 原子写 + 800ms 去抖；单文件 ≤4MB、单会话 ≤500 事件 |
| 翻页/缺口请求放大 | 缺口补齐最多 6 页（≤300 事件）；翻页仍按键触发 |
| 合并后滚动跳动 | items key 稳定（`e:<seq>` / `tool:<callId>`），LazyColumn 按 key 保持位置 |

## 9. 人工门禁

- 3 个产品取舍已确认（D1–D3）。
- 不 push、不开 PR、不发 Release；本地分支 + 验收包交用户。
- 真机验证涉及覆盖安装 App（同签名可覆盖）；断网验证若需关手机无线/改系统设置，先征得用户同意。
