package com.smallora.dshmobile.core

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * 对话历史本地缓存（纯 JVM，不依赖 Android API，可 JVM 单测）。
 *
 * 目录布局：`rootDir/<serverKey>/<sessionFileName(sessionId)>.json`，每个（服务器, 会话）一个文件。
 * 文件格式见 SPEC §7：version/sessionId/serverKey/cursor/hasMoreOlder/cwd/updatedAt/projections/events。
 *
 * 设计约束：
 * - 写入：同目录临时文件 + rename 的原子写；失败删除临时文件，磁盘上不残留 `.tmp-*`；
 * - 读取：坏 JSON / 版本不符 / 会话不符一律删除该文件后返回 null，**永不抛异常**；
 * - 容量：单文件超 [Limits.maxFileBytes] 时从最旧事件丢弃（并强制 hasMoreOlder=true）；
 * 写完后若文件数或总字节超限，按文件修改时间最旧优先淘汰，且不淘汰本次刚写的文件；
 * - 线程安全：所有公开方法 `@Synchronized`；IO 为阻塞调用，调用方应在 IO 线程执行。
 *
 * 注意：缓存内容为明文对话数据，存放于应用私有目录；`clearAll` 供设置页「清除对话缓存」使用。
 */
class ChatHistoryCache(
    private val rootDir: File,
    private val limits: Limits = Limits(),
) {

    // ---- 数据形状 ----

    /** 容量上限：会话文件数、总字节数、单文件字节数、单会话事件数。 */
    data class Limits(
        val maxSessions: Int = 60,
        val maxTotalBytes: Long = 64L * 1024 * 1024,
        val maxFileBytes: Long = 4L * 1024 * 1024,
        val maxEventsPerSession: Int = 500,
    )

    /**
     * 一个（服务器, 会话）的缓存内容。
     * [events] 为 durable session 事件对象（含 type/seq/time/data），seq 升序；
     * [projections] 为裁剪后的 snapshot.projections.values（title/goal/todos/modelSelection）；
     * [cursor] 是最近一次已知 follow cursor，未知为 -1。
     */
    data class CachedHistory(
        val sessionId: String,
        val serverKey: String,
        val events: List<JSONObject>,
        val projections: JSONObject?,
        val cwd: String?,
        val hasMoreOlder: Boolean,
        val cursor: Long,
        val updatedAt: Long,
    )

    /** 缓存占用统计。 */
    data class Stats(val sessions: Int, val bytes: Long)

    /** 临时文件序号：save 已同步，进程内唯一即可（配合 nanoTime 保证同目录不重名）。 */
    private var tempSequence = 0L

    // ---- 读取 ----

    /**
     * 读取缓存。文件不存在返回 null；读取/解析失败、版本不符、sessionId 不符时删除该文件并返回 null。
     * 本方法保证不抛异常（损坏缓存按「无缓存」降级）。
     */
    @Synchronized
    fun load(serverKey: String, sessionId: String): CachedHistory? {
        val file = fileFor(serverKey, sessionId)
        if (!file.isFile) return null
        val root = try {
            JSONObject(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            // 坏 JSON / 不是对象 / 读取失败：丢弃文件，调用方按无缓存处理
            file.delete()
            return null
        }
        if (root.optInt("version", -1) != FORMAT_VERSION) {
            file.delete()
            return null
        }
        val storedSessionId = jsonString(root, "sessionId") ?: run {
            file.delete()
            return null
        }
        if (storedSessionId != sessionId) {
            file.delete()
            return null
        }
        val cached = CachedHistory(
            sessionId = storedSessionId,
            serverKey = jsonString(root, "serverKey") ?: serverKey,
            events = normalizeEvents(root.optJSONArray("events")),
            projections = jsonObjectOrNull(root, "projections"),
            cwd = jsonString(root, "cwd"),
            hasMoreOlder = root.optBoolean("hasMoreOlder", false),
            cursor = if (!root.has("cursor") || root.isNull("cursor")) -1L else root.optLong("cursor", -1L),
            updatedAt = if (!root.has("updatedAt") || root.isNull("updatedAt")) {
                file.lastModified()
            } else {
                root.optLong("updatedAt", file.lastModified())
            },
        )
        // LRU：读一次算一次访问，刷新 mtime，容量淘汰时优先保留最近打开过的会话
        // （updatedAt 已在新值落盘前读取，不受影响；失败忽略——LRU 退化不影响正确性）
        file.setLastModified(System.currentTimeMillis())
        return cached
    }

    /**
     * 按 seq 升序归一化事件：非 JSONObject 项丢弃；无 seq（<0）的事件保持出现顺序排最前；
     * 同 seq 去重保留最后一个，保证重放时不会因重复事件产生重复气泡。
     */
    private fun normalizeEvents(array: JSONArray?): List<JSONObject> {
        if (array == null) return emptyList()
        val parsed = ArrayList<JSONObject>(array.length())
        for (index in 0 until array.length()) {
            array.optJSONObject(index)?.let { parsed.add(it) }
        }
        // sortedBy 是稳定排序：无 seq 的事件（统一 -1）之间保持出现顺序
        val sorted = parsed.sortedBy { eventSortKey(it) }
        val out = ArrayList<JSONObject>(sorted.size)
        for (event in sorted) {
            val seq = eventSeq(event)
            val previous = out.lastOrNull()
            if (seq >= 0 && previous != null && eventSeq(previous) == seq) {
                out[out.size - 1] = event
            } else {
                out.add(event)
            }
        }
        return out
    }

    // ---- 写入 ----

    /**
     * 保存缓存（原子写 + 单文件裁剪 + 容量淘汰）。
     * 事件顺序保持调用方传入顺序写盘（调用方保证 seq 升序）；
     * 内部 RuntimeException / IOException 可向上抛，调用方自行 runCatching。
     */
    @Synchronized
    fun save(history: CachedHistory) {
        val target = fileFor(history.serverKey, history.sessionId)
        val dir = target.parentFile ?: throw IOException("缓存目录无效：$rootDir")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("无法创建缓存目录：$dir")
        }
        // 清掉上次异常中止可能残留的临时文件，保证目录里只有 *.json
        sweepTemporaryFiles()

        // ---- 单会话条数上限：从最旧事件开始丢弃（防御调用方未裁剪） ----
        var events = history.events
        var hasMoreOlder = history.hasMoreOlder
        if (limits.maxEventsPerSession > 0 && events.size > limits.maxEventsPerSession) {
            events = events.takeLast(limits.maxEventsPerSession)
            hasMoreOlder = true
        }

        // ---- 单文件容量：从最旧事件开始丢弃，直到整文件字节数不超过 maxFileBytes ----
        var payload = encode(history, events, hasMoreOlder)
        if (limits.maxFileBytes > 0 && utf8Length(payload) > limits.maxFileBytes && events.isNotEmpty()) {
            // 事件按 seq 升序，丢最旧的 = 从头部丢；体积随保留条数单调，二分找最少丢弃条数
            var low = 1
            var high = events.size
            while (low < high) {
                val mid = (low + high) / 2
                val candidate = encode(history, events.drop(mid), true)
                if (utf8Length(candidate) <= limits.maxFileBytes) high = mid else low = mid + 1
            }
            events = events.drop(low)
            hasMoreOlder = true
            payload = encode(history, events, hasMoreOlder)
        }

        // ---- 原子写：同目录唯一临时文件 → rename；任何失败都删除临时文件 ----
        val temp = File(dir, "${target.name}.tmp-${System.nanoTime()}-${++tempSequence}")
        try {
            temp.writeText(payload, Charsets.UTF_8)
            if (!temp.renameTo(target)) {
                // 少数平台 rename 不能覆盖已存在文件：退化为删除后重命名
                target.delete()
                if (!temp.renameTo(target)) throw IOException("缓存文件重命名失败：$target")
            }
        } finally {
            if (temp.exists()) temp.delete()
        }

        // ---- 容量淘汰：最旧优先，绝不淘汰本次刚写的文件 ----
        evict(justWritten = target)
    }

    /** 序列化整文件；projections 可缺省，cwd 为 null 时写 JSON null。 */
    private fun encode(history: CachedHistory, events: List<JSONObject>, hasMoreOlder: Boolean): String {
        val eventsArray = JSONArray()
        for (event in events) eventsArray.put(event)
        val root = JSONObject()
        root.put("version", FORMAT_VERSION)
        root.put("sessionId", history.sessionId)
        root.put("serverKey", history.serverKey)
        root.put("cursor", history.cursor)
        root.put("hasMoreOlder", hasMoreOlder)
        root.put("cwd", history.cwd ?: JSONObject.NULL)
        root.put("updatedAt", history.updatedAt)
        history.projections?.let { root.put("projections", it) }
        root.put("events", eventsArray)
        return root.toString()
    }

    /** 容量淘汰：递归扫描 rootDir 下所有 *.json，超限时按 lastModified 最旧优先删除。 */
    private fun evict(justWritten: File) {
        val files = collectJsonFiles()
        var count = files.size
        var totalBytes = files.fold(0L) { acc, file -> acc + file.length() }
        if (count <= limits.maxSessions && totalBytes <= limits.maxTotalBytes) return
        val writtenPath = justWritten.absolutePath
        for (file in files.sortedBy { it.lastModified() }) {
            if (count <= limits.maxSessions && totalBytes <= limits.maxTotalBytes) return
            if (file.absolutePath == writtenPath) continue
            val size = file.length()
            if (file.delete()) {
                count -= 1
                totalBytes -= size
            }
        }
    }

    // ---- 删除与统计 ----

    /** 删除某个（服务器, 会话）的缓存文件；不存在时静默。 */
    @Synchronized
    fun delete(serverKey: String, sessionId: String) {
        fileFor(serverKey, sessionId).delete()
    }

    /** 清空全部缓存（rootDir 保留）；调用后 [stats] 必为 0。 */
    @Synchronized
    fun clearAll() {
        val children = rootDir.listFiles() ?: return
        for (child in children) deleteTree(child)
        if (!rootDir.exists()) rootDir.mkdirs()
    }

    /** 递归统计 rootDir 下 *.json 文件数与总字节数（不含目录、临时文件）。 */
    @Synchronized
    fun stats(): Stats {
        val files = collectJsonFiles()
        return Stats(files.size, files.fold(0L) { acc, file -> acc + file.length() })
    }

    // ---- 路径与文件工具 ----

    /** 缓存文件路径：`rootDir/<serverKey>/<sessionFileName(sessionId)>.json`。 */
    private fun fileFor(serverKey: String, sessionId: String): File {
        val dir = File(rootDir, serverDirName(serverKey))
        return File(dir, sessionFileName(sessionId) + ".json")
    }

    /** serverKey 落到目录名：已符合安全格式时原样使用，否则归一化 + hash 兜底（与 load 保持一致）。 */
    private fun serverDirName(serverKey: String): String {
        val raw = serverKey.trim()
        if (raw.isEmpty()) return UNKNOWN_SERVER_KEY
        if (SAFE_SERVER_DIRECTORY.matches(raw) && raw != "." && !raw.contains("..")) return raw
        val segment = sanitizeSegment(raw)
            .take(MAX_SERVER_SEGMENT_LENGTH)
            .trim('-', '.')
            .ifEmpty { FALLBACK_SERVER_SEGMENT }
        return "$segment-${sha256Hex(raw).take(8)}"
    }

    /** 递归收集所有 *.json（跳过目录与临时文件）。 */
    private fun collectJsonFiles(): List<File> {
        val out = ArrayList<File>()
        collectJsonFilesUnder(rootDir, out)
        return out
    }

    private fun collectJsonFilesUnder(dir: File, out: MutableList<File>) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) {
                collectJsonFilesUnder(child, out)
            } else if (child.name.endsWith(".json")) {
                out.add(child)
            }
        }
    }

    /** 删除 rootDir 下所有 `.tmp-*` 残留（正常路径下 save 的 finally 已删除，此处兜底异常中止）。 */
    private fun sweepTemporaryFiles() {
        sweepTemporaryFilesUnder(rootDir)
    }

    private fun sweepTemporaryFilesUnder(dir: File) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) {
                sweepTemporaryFilesUnder(child)
            } else if (child.name.contains(".tmp-")) {
                child.delete()
            }
        }
    }

    private fun deleteTree(file: File) {
        if (file.isDirectory) {
            file.listFiles()?.forEach { deleteTree(it) }
        }
        file.delete()
    }

    companion object {

        const val FORMAT_VERSION = 1

        /**
         * 服务器缓存键：`sanitize(authority) + "-" + sha256(归一化 base) 前 8 位`。
         * 空白/空串 → "unknown"；输出仅 [a-z0-9._-]、长度有界、稳定（同一 base 恒等）。
         */
        fun serverKey(base: String): String {
            val normalized = base.trim().trimEnd('/')
            if (normalized.isEmpty()) return UNKNOWN_SERVER_KEY
            val segment = sanitizeSegment(authorityOf(normalized))
                .take(MAX_SERVER_SEGMENT_LENGTH)
                .trim('-', '.')
                .ifEmpty { FALLBACK_SERVER_SEGMENT }
            return "$segment-${sha256Hex(normalized).take(8)}"
        }

        /**
         * 会话文件名（不含 .json 后缀）：安全字符集 `[A-Za-z0-9_-]{1,80}` 原样返回，
         * 否则 `h-` + sha256 前 32 位 hex（含中文/斜杠/超长 id 等均安全且不碰撞）。
         */
        fun sessionFileName(sessionId: String): String =
            if (SAFE_SESSION_NAME.matches(sessionId)) {
                sessionId
            } else {
                HASHED_FILE_PREFIX + sha256Hex(sessionId).take(32)
            }
    }
}

// ---- 文件级常量与纯函数（org.json 宽松取值 + 文件名安全化） ----

private const val UNKNOWN_SERVER_KEY = "unknown"
private const val HASHED_FILE_PREFIX = "h-"
private const val FALLBACK_SERVER_SEGMENT = "srv"
private const val MAX_SERVER_SEGMENT_LENGTH = 48
private const val SHA256_HEX = "0123456789abcdef"

/** 会话文件名安全字符集（契约固定）。 */
private val SAFE_SESSION_NAME = Regex("^[A-Za-z0-9_-]{1,80}$")

/** serverKey 目录名安全字符集（额外允许 '.'，用于域名/IP）。 */
private val SAFE_SERVER_DIRECTORY = Regex("^[a-z0-9._-]{1,80}$")

private fun jsonString(obj: JSONObject, key: String): String? {
    if (!obj.has(key) || obj.isNull(key)) return null
    return obj.optString(key).takeIf { it.isNotEmpty() && it != "null" }
}

private fun jsonObjectOrNull(obj: JSONObject, key: String): JSONObject? {
    if (!obj.has(key) || obj.isNull(key)) return null
    return obj.optJSONObject(key)
}

private fun eventSeq(event: JSONObject): Long =
    if (!event.has("seq") || event.isNull("seq")) -1L else event.optLong("seq", -1L)

/** 排序键：无 seq / 负 seq 统一 -1（排最前），其余按 seq 升序。 */
private fun eventSortKey(event: JSONObject): Long = eventSeq(event).takeIf { it >= 0 } ?: -1L

private fun utf8Length(text: String): Long = text.toByteArray(Charsets.UTF_8).size.toLong()

private fun sha256Hex(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    val out = StringBuilder(digest.size * 2)
    for (byte in digest) {
        val value = byte.toInt() and 0xff
        out.append(SHA256_HEX[value ushr 4]).append(SHA256_HEX[value and 0x0f])
    }
    return out.toString()
}

/**
 * 取 URL 的 authority 部分：去 scheme、去 path/query/fragment、去 userinfo。
 * 非 URL（如纯主机名）原样返回，由 [sanitizeSegment] 处理。
 */
private fun authorityOf(base: String): String {
    var rest = base
    val schemeIndex = rest.indexOf("://")
    if (schemeIndex >= 0) rest = rest.substring(schemeIndex + 3)
    val endIndex = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
    if (endIndex >= 0) rest = rest.substring(0, endIndex)
    val atIndex = rest.lastIndexOf('@')
    if (atIndex >= 0) rest = rest.substring(atIndex + 1)
    return rest
}

/**
 * 文件名安全化：只保留 `[a-z0-9._-]`，其余折叠为 '-'（无前导 '-'、无连续 '-'），
 * 并折叠连续 '.' 避免出现 `..` 路径语义。
 */
private fun sanitizeSegment(raw: String): String {
    val out = StringBuilder(raw.length)
    var previousDash = false
    for (source in raw.lowercase()) {
        val safe = when {
            source in 'a'..'z' || source in '0'..'9' || source == '.' || source == '_' || source == '-' -> source
            else -> '-'
        }
        if (safe == '-') {
            if (out.length == 0 || previousDash) {
                previousDash = true
                continue
            }
            previousDash = true
        } else {
            previousDash = false
        }
        out.append(safe)
    }
    var cleaned = out.toString().trim('-', '.')
    while (cleaned.contains("..")) cleaned = cleaned.replace("..", ".")
    return cleaned.trim('-', '.')
}
