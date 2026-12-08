# CHANGELOG

本项目按 `v0.1.x` 迭代；每个 GitHub Release 附带 arm64 APK 与插件 tgz。

## v0.1.17（2026-12-08）

**修复：进入会话停在最上面、不显示最新对话（需手动下滑）**
- 根因：`ChatScreen` 的「自动滚到底部」只依赖 `stickToBottom`，而该状态由列表布局事件维护；本地缓存让历史**在首帧布局前**就批量到达，`scrollToItem` 此时可能被按「0 条」夹回顶部，随后不再有滚动触发，于是停在最上面。
- 修复：新增「首批内容」标记 `didInitialScroll`：首次出现内容时先等 `LazyLayout` 完成一次布局（`layoutInfo.totalItemsCount > 0`），再**无条件**滚到最后一个条目并恢复 `stickToBottom=true`；之后的新内容仍按「用户在底部才跟随」的原有逻辑。返回列表再进入同一会话（内存态已有消息）同样生效。
- 说明：仅 App 侧 UI 修复；插件/网关无功能变化（随 Release 同步版本号）。建议升级到本版。

## v0.1.16（2026-12-08）

**修复：独立审查发现的对话缓存回归（v0.1.15）**
- **P0：500 条上限误套在内存/UI 索引**。v0.1.15 的 `trimEventsLocked` 在 `loadOlder` 合并时也会执行且丢最旧：缓存已满 500 条后上滑翻页变成「无操作」（刚拉到的事件立即被裁掉、重复请求同一页），打开中的会话超过最新 500 条的历史也会从界面消失。修复：**500 条只约束落盘**（`takeHistorySnapshot` 裁剪，存储层 `Limits.maxEventsPerSession` 兜底），内存/UI 索引不裁剪；补回归测试「索引 500 条后 `loadOlder` 仍能看到更早事件」。
- **P1：翻页/缺口补齐抹掉流式回答**。`renderHistory` 用 `replayHistory` 重建 items 时清掉了不落盘的 `assistant-stream` 占位项，流式回答文本被清零。修复：`replayHistory(..., keepStreaming=true)` 保留流式项；快照路径传 false 由 `applyAssistantStreamBaseline` 重建，避免文本重复。补「流式中 `loadOlder` 不丢文本」测试。
- **P1：`renderHistory` 读索引与写 UI 非原子**，可能与 StreamPump 实时事件交错丢条目。修复：读索引 + `updateChat(replay)` 放在同一把会话锁内，事件路径改为**先入索引再更新 UI**。
- **P2：去抖是 leading-reset**，持续事件时整轮不落盘。修复：改为至多每 800ms 写一次、**不重置**已排队的写（与「进程被杀最多丢 0.8s」一致）。
- **P2：缺口补齐不完整时界面不刷新/不落盘，且 >6 页留下永久空洞**。修复：改为扫描索引内部缺口、最多 10 页 × 100 条，每轮重新检测；不足时保留缺口下次继续补；补齐后统一重放+落盘。
- **P2：清缓存后被已打开会话写回**。修复：设置页清除前先调 `SessionRepository.clearChatCache()`（取消待写任务 + 丢弃内存索引）再删文件。
- 测试：新增/加强 7 例（缓存 18、合并 9、仓库 13，共 40 例）；全量 JVM 214/214。文档同步（架构/契约）。
- 说明：仅 App 侧修复；插件/网关无功能变化（随 Release 同步版本号）。**v0.1.15 的缓存问题建议升级到本版**。

## v0.1.15（2026-12-08）

**新增：对话历史本地缓存 + 增量拉取**
- 进入会话先渲染本地缓存（进程重启/断网也能立即看到已拉取的历史），再开 `session/follow` 增量合并，不再整屏重拉。
- 快照按 `seq` 合并进内存索引，本地更早历史保留、不被服务端快照清空；标题/目标/待办/模型选择等投影按快照覆盖更新。
- 本地缓存末尾与新快照起点之间存在 `seq` 缺口时，自动用 `session/page` 有界补齐（最多 6 页 × 50 条）；向上翻页从本地最小 seq 继续拉更早记录并写回缓存。
- 容量受控：每会话最多 500 条事件；会话文件 ≤ 60 个、总字节 ≤ 64MB、单文件 ≤ 4MB；单文件超限从最旧事件裁剪并标记「还有更早」，文件级按修改时间最旧优先淘汰（LRU）。
- 落盘为同目录临时文件 + rename 的原子写；损坏/版本不符的缓存文件读取时自动删除并按无缓存重拉，不崩溃。流式增量帧（`assistant-stream`）与图片字节不落盘。
- 设置页「存储」新增「清除对话缓存」：显示「已缓存 N 个会话 · X MB」，二次确认后清空所有服务器的缓存。
- 新增 JVM 单测：`ChatHistoryCacheTest`（17 例，存储格式/roundtrip/损坏与版本容错/LRU 淘汰/裁剪）、`ChatHistoryMergeTest`（8 例，缓存重放与快照合并等价）、`ChatHistoryRepositoryTest`（8 例，缓存命中/快照合并/缺口补齐/翻页写回/重启/多服务器/无缓存回归/损坏容错）。
- 说明：本功能仅 App 侧，插件/网关**无变化**（无需重装插件即可用新 App）；缓存不含会话列表与图片字节，无加密、无开关。
- 证据：JVM 单测 207/207（新增 33 例）；网关 `npm run check` 26/26 + `npm test` 52/52；release APK 门禁通过（versionName 0.1.15 / versionCode 115 / arm64 / 签名证书 SHA-256）；真机由用户在 GitHub Release 下载自测。

## v0.1.14（2026-11-25）

**修复：Markdown 表格原样显示成竖线文本**
- 根因：`ui/md/Markdown.kt` 的块级解析只有段落 / 标题 / 代码块 / 列表 / 引用 / 分隔线，**没有表格分支**；`| 位置 | 处理 |`、`| --- | --- |` 与数据行被当成普通段落逐行拼接，长路径在手机上占满整屏、失去表格语义。
- 修复：新增 GFM 管道表格解析（表头 + 分隔行 + 数据行；前后竖线可省；`\|` 转义；行内 code 里的 `|` 不切分；`:---` / `---:` / `:---:` 对齐；行数归一化；流式半张表不误判）。聊天页新增网格渲染：圆角边框 + 表头浅底 + 行列分隔线，列宽按内容比例分配（权重 6..20，长路径不会把短列挤成竖排单字），单元格内换行、不横向滚动。
- 新增 `MarkdownTableTest`（18 例）。

**修复：工作区相对路径链接整段语法外露**
- 根因：行内链接只接受 `http(s)://` / `mailto:`；`[ReturnReportStartupCatchUp.kt](amazonData/src/main/kotlin/...)` 这类工作区相对路径不满足安全 scheme，整段回退成字面文本。
- 修复：**路径形态**的相对路径链接（含 `/` 的路径、`<带空格路径>`、`#锚点`、`README.md` 这类文件名）只显示可读标签，不显示也不点击原始路径；`javascript:` / `data:` / `file:` 等危险 scheme 与非路径文字目标（如 `[详见](见下节)`）仍按字面显示，`http(s)` / `mailto` 仍可点击。
- 插件/网关随 Release 同步到 `0.1.14`（仅版本号，无功能变化；本修复只涉及 App，已装 0.1.13 插件的机器不需要重装插件）。
- 证据：JVM 单测 174/174、网关 `npm run check` 26/26 + `npm test` 52/52、release APK 门禁（签名证书 SHA-256 与历史一致）、
  真机（MI 6 / Android 14）前后对比 + 独立验证 PASS；详见 `.ai/md-table-render/`（本地流程产物，不入库）。

## v0.1.13（2026-11-22）

**新增：新建会话时选择工作区**
- App 现在消费 DSH `workspace/follow` 流（新增网关流白名单 `workspace/follow`），拿到真实 Workspace 注册表（workspaceId/title/path）；
- 「+ 新建」在有工作区时弹出选择器（默认工作区 / 各工作区），`session/create` 携带 `workspaceId`。

**修复：归档后的会话仍显示在列表**
- 根因：`session/list` 仍会返回已归档会话，App 归档后只在本地移除一次，刷新后又被加回；且未消费 DSH 的归档集合。
- 修复：消费 `workspace/follow` 的 `archivedSessionIds`（baseline/replace/archived 帧），列表 / 搜索 / 工作区计数统一排除归档会话；`workspace/archiveSession` 返回值也同步集合，归档后立即消失，其他设备取消归档会恢复。
- 新增 `WorkspaceFramesTest` / `WorkspaceRepositoryTest`。

- 插件/网关随 Release 同步到 `0.1.13`（新增 `workspace/follow` 流白名单；安装后需重启 DSH 生效）。

## v0.1.12（2026-11-15）

**修复：后台进程 / 子 Agent 消息被误展示为「排队」消息**
- 根因：DSH 的 `inbox.next-turn/next-step` 除人类排队消息外，还会注入后台任务完成通知（`source.kind="tool-jobs"`）、子 Agent 结算/互通（`subagent-settled` / `agent-message`）、团队消息（`team-message`）、goal 等续跑消息；App 解析排队消息时未检查 `source`，把这些内部消息也当作「排队 N 条」展示。
- 修复：排队消息只保留 `source.kind == "user"`；缺 `source` 的历史数据兼容保留。新增 `QueuedMessageSourceTest` 覆盖人类 / 后台任务 / 子 Agent / 团队 / goal 混合 inbox。
- 说明：这些注入消息本来也不会出现在 App 聊天正文（`ChatReducer` 同样按 `source.kind` 过滤用户气泡），本次只修「排队」区域的漏网。

**修复：已完成的目标卡片长期占位、遮挡后续内容**
- 根因：目标卡片在聊天页底部常驻，`goal.phase == "complete"` 后仍一直渲染，压缩消息/输入区空间。
- 修复：目标完成（`complete`/`completed`）时**自动隐藏**；卡片右上角新增「✕」可**手动关闭**任意阶段的目标（按 `goal.id` 记住，新目标会重新展示）。
- 新增 `GoalCardVisibilityTest`（完成自动隐藏、手动关闭只隐藏该目标、新目标重新展示）。

- 插件/网关功能无变化，版本号随 Release 同步为 `0.1.12`（Release 资产含插件 tgz）。

## v0.1.11（2026-11-15）

**修复：搜索在当前主机不可用时的体验**
- 主机 DSH 未挂载 `session-query` 时 `session/search` 被禁用；App 不再弹英文上游原文，改为中文提示「当前主机未启用会话搜索（需 DSH 挂载 session-query 组件）」，并避免每次输入重复请求。

**新增：Tool 结果中的图片渲染**
- `tool/result` 的 image 内容块（内联 `data` / `attachment`）解析为 `ChatItem.Tool.images`，在工具结果区按统一图片管线渲染（加载/缓存/全屏预览）；结果文本只取 text 块，不再显示 `[图片]` 占位。

**新增：Markdown 表格内的图片解析**
- 表格单元格内 `![alt](src)` 会被抽取并渲染在该表格之后；单元格保留 alt（空 alt → `[图片]`），不再原样显示图片语法。

**工程化（CI/质量）**
- CI 补网关门禁：`npm run check && npm test`（此前 CI 只跑 Android，51 个网关测试未在 CI 执行）。
- GitHub Actions 升级：`checkout@v7`、`setup-java@v6`、`cache@v6`、`upload-artifact@v7`，并新增 `setup-node@v7`（修掉 Node20 弃用/`setup-java@v4` 停止维护告警）。
- versionCode 统一：tag 构建与 `scripts/build-apk.sh` 统一为 `major*10000+minor*100+patch`（0.1.10→110、0.1.11→111），修掉本地 `git describe` 带后缀导致的计算错误。
- 启用 Android lint 门禁（`abortOnError/checkReleaseBuilds=true` + CI `:app:lintRelease`），并修复 lint 报出的 `InputStream.readNBytes` API 33 兼容问题（minSdk 31）。

**路线图**
- 明确不再做：iOS/鸿蒙、云中转 relay/E2EE（用户决策 2026-11-15），已从 SPEC/STATUS backlog 移除。

- 插件/网关功能无变化，版本号随 Release 同步为 `0.1.11`（Release 资产含插件 tgz）。

## v0.1.10（2026-11-15）

**修复：对话列表展示子 Agent 会话**
- 根因：DSH `session/list` 会把子 Agent 的 child session（`origin: "subagent"` + `parentSessionId`）与人类根会话一起返回，App 未过滤，导致「对话」列表、工作区计数、搜索结果出现子 Agent 会话（本机实测 85 条中 40 条为子 Agent）。
- 修复：App core 按 `origin = "subagent"` 判定并隐藏（`SessionRow.isSubagent`）；列表/工作区/搜索三个消费点都过滤。**不按 `parentSessionId` 过滤**：`session/fork` 分支会话同样带父会话 id 但无 `origin`，属于人类对话，继续展示。
- 证据：新增 `SubagentSessionFilterTest`（6 用例，含 fork 不被误伤回归）；修复前在 BASE `03c9de3` 的临时 worktree 上用同一红测试复现失败、修复后通过；Android JVM 单测 120/120；live DSH 列表 85 → 45 条；真机全量滚动核对 46/46 根会话、0 子 Agent 会话。

**修复：「对话」页顶部多出一条状态栏高度的空白**
- 根因：外层 `Scaffold`（`ui/App.kt`）已为整个 App 消费系统栏安全区，内层 `SessionsScreen` 的 `Scaffold` 又按默认 `contentWindowInsets` 再消费一次 → 顶部叠加两个状态栏高度（本机状态栏 140px）。
- 修复：内层 Scaffold 设 `contentWindowInsets = WindowInsets(0, 0, 0, 0)`，系统栏安全区只由外层统一处理（底部导航栏内边距同步修正）。
- 证据：真机顶栏分隔线 y=449 → 309（状态栏 140 + 52dp 顶栏 169 = 309），与聊天页（44dp 顶栏）一致；其它页面无变化；Android 单测/网关门禁全绿。

- 插件/网关功能无变化，版本号随 Release 同步为 `0.1.10`（Release 资产含插件 tgz）。

## v0.1.9（2026-11-15）

**图片显示修复**
- App 附件图片 / Markdown 图片无法显示：根因是 `ApiClient.fetchAttachment` / `fetchFile` 的 OkHttp 响应体读取在主线程执行（`NetworkOnMainThreadException`）；已移入 `Dispatchers.IO`。
- 支持 Markdown 图片 `![alt](src)`：工作区相对/绝对路径（经网关文件接口）、`http(s)` 外链、`data:` 内联；代码块内不解析；图片按段落渲染，点击全屏预览。
- 图片占位现在显示具体错误原因，便于排查。
- 附件图标/图片链路：DSH `attachment` 引用 → `GET /api/attachment` → 1600px 采样 + 20 张 LRU。
- 插件版本同步 0.1.9；网关 51 测试、Android 114 测试全绿。

## v0.1.8（2026-11-15）

**官方图标 + 图片附件显示**
- 应用图标改为 DSH 官方鲸鱼 logo + 下方「Harness」字样（白底圆角）；通知栏小图标同步为鲸鱼剪影。
- 新增图片附件读取链路：
  - 插件 `GET/HEAD /mobile/api/session-file?sessionId=&attachmentId=<64hex>`（in-process `sessionController.inspect` + `attachments.readImage/readFileStream`）。
  - 网关 `GET/HEAD /api/attachment`（Bearer → 上游 Cookie 代理，流式透传，不转发客户端凭据）。
  - App 解析 `{type:'image', attachment:{attachmentId:'sha256:…'}}` 并渲染（1600px 采样、20 张 LRU、失败占位、全屏预览）。
- 真实 DSH 验证：附件字节 sha256 与 `attachmentId` 完全一致（插件与网关两侧）。

## v0.1.7 及更早（中间版本未单独发布 Release）

- v0.1.7：通知图标与图标资源准备（未单独发版）。
- v0.1.6：模型/权限从顶栏移入「＋」功能菜单（顶栏恢复完整标题）；排队消息行内「插队/删除」；图标去信号弧、鲸鱼居中放大。
- v0.1.5：排队消息展示；权限切换 chip 与 `/permission` 指令；斜杠指令菜单（`/compact` `/export` `/feedback` `/goal` `/permission` `/plan`）；网关白名单扩展；真实 DSH 协议核对。
- v0.1.4：聊天中间过程合并为「过程 · N 项」默认收起；修复 reasoning 内容混入正文。
- v0.1.3：修复对话列表/聊天加载失败（`NetworkOnMainThreadException`，OkHttp 响应体读取移入 IO）。
- v0.1.2：插件面板新增设备管理（在线状态/撤销）；`/health.upstream.ok` 修复（WS hub 已连接即 ok）；对话页下拉刷新、工作区筛选；App/插件移除「远程访问」说明（只保留文档）。
- v0.1.1：首个公开版本（替换因签名密钥入库而撤回的 v0.1.0）：DSH 插件 + 零依赖网关 + 原生 Kotlin/Compose App；口令登录、设备 token、HTTP 长轮询事件通道（兼容不透传 WebSocket 的 Cloudflare 通道）、文件传输、通知与后台轮询；90+ 项测试与独立安全审查问题修复。
