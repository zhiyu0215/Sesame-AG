package io.github.aoguai.sesameag.util

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 风控全局黑名单。
 *
 * 解决的问题：同一个任务**每天**都命中风控，说明这条任务本身已经不可用，
 * 继续请求只会加重风控并刷屏。因此在同一任务连续命中 [HITS_TO_BLOCK] 次风控后，
 * 自动把它加入黑名单，之后执行到它时直接跳过并输出「命中黑名单，暂不执行」。
 *
 * 三条刻意的设计：
 * 1. **全局**：文件放在 `config/risk_blacklist.json`（不带用户目录），换账号后依然生效，
 *    因为反复命中风控是任务本身的问题，不是某个账号的问题。
 * 2. **连续**：只要该任务成功执行过一次就清零连续计数（[recordTaskSucceeded]），
 *    偶发风控不会攒成黑名单。
 * 3. **可编辑**：条目里区分「自动加入」与「手动加入」，用户可以在「任务黑名单」页删除或自行添加。
 *
 * 存储用 `org.json` 手写序列化，不用 Jackson：本对象会在宿主进程里被任务流调用，
 * 结构简单且必须能容忍旧文件损坏，解析失败时按空名单处理即可。
 */
object RiskBlacklist {

    /** 连续命中多少次风控后自动拉黑。 */
    const val HITS_TO_BLOCK = 3

    /** 黑名单文件（全局，不在用户目录下）。 */
    private const val FILE_NAME = "risk_blacklist.json"

    private const val VERSION = 1

    /** 白名单里单条目的别名上限，避免无意义膨胀。 */
    private const val MAX_KEYS_PER_ENTRY = 6

    private const val MAX_REASON_LENGTH = 120

    /** 一条黑名单：用户看到的「模块 + 任务」，内部用 keys 匹配。 */
    data class Entry(
        val module: String,
        val keys: List<String>,
        val title: String,
        val reason: String,
        val addedAt: Long,
        val hits: Int,
        val manual: Boolean,
    ) {
        /** 展示名：标题优先，没有标题就退回第一个标识。 */
        val displayTitle: String
            get() = title.ifBlank { keys.firstOrNull().orEmpty() }

        val identity: String
            get() = "$module|${keys.firstOrNull().orEmpty()}"
    }

    /** 一次风控登记的结果，供调用方决定要不要额外提示。 */
    data class HitResult(
        val hits: Int,
        val blocked: Boolean,
        val entry: Entry?,
    )

    /** 连续命中计数（不落成黑名单前只在这里攒）。 */
    private data class Streak(
        val module: String,
        val keys: MutableList<String>,
        var title: String,
        var hits: Int,
        var reason: String,
        var updatedAt: Long,
    )

    private val lock = Any()

    private val blocked = LinkedHashMap<String, Entry>()

    private val streaks = LinkedHashMap<String, Streak>()

    private var loaded = false

    private fun storeFile(): File = Files.child(Files.CONFIG_DIR, FILE_NAME)

    // ---------------------------------------------------------------- 查询

    /**
     * 强制重新读盘。
     *
     * 宿主进程和模块界面是两个进程，各自有一份内存缓存：用户在界面上删除/添加后，
     * 宿主里那份缓存不会自动失效，所以每次任务流开始新一轮时调这里重读一次文件。
     */
    @JvmStatic
    fun refresh() {
        synchronized(lock) {
            loaded = false
            blocked.clear()
            streaks.clear()
            ensureLoaded()
        }
    }

    /** 全部黑名单条目，按「是否自动加入 → 模块 → 任务名」排序。 */
    @JvmStatic
    fun entries(): List<Entry> = synchronized(lock) {
        ensureLoaded()
        blocked.values.sortedWith(
            compareBy({ it.manual }, { it.module }, { it.displayTitle }),
        )
    }

    /**
     * 判断该任务是否在黑名单里，命中返回对应条目，否则 null。
     *
     * [keys] 传该任务可能用到的所有标识（业务标识、任务 id），任一命中即算命中，
     * 这样不同动作（领取/完成）产生的不同 key 也能对上同一条黑名单。
     */
    @JvmStatic
    fun isBlocked(module: String?, keys: Collection<String>): Entry? {
        return synchronized(lock) {
            ensureLoaded()
            val moduleName = normalizeModule(module)
            val candidates = normalizeKeys(keys)
            if (candidates.isEmpty()) return null
            blocked.values.firstOrNull { it.module == moduleName && it.matches(candidates) }
        }
    }

    // ---------------------------------------------------------------- 写入

    /**
     * 登记一次风控命中；达到阈值时自动拉黑。
     *
     * @param keys 任务标识（[isBlocked] 用同一套），第一个非空值作为主键。
     * @param title 任务标题，展示给用户。
     * @param kind 风控类型（业务限流 / 风控拦截），写进条目原因。
     */
    @JvmStatic
    fun recordRiskHit(
        module: String?,
        keys: Collection<String>,
        title: String?,
        kind: String?,
    ): HitResult {
        return synchronized(lock) {
            ensureLoaded()
            val moduleName = normalizeModule(module)
            val candidates = normalizeKeys(keys)
            if (candidates.isEmpty()) {
                return HitResult(hits = 0, blocked = false, entry = null)
            }
            val primaryKey = "$moduleName|${candidates.first()}"

            val existingEntry = blocked.values.firstOrNull { it.module == moduleName && it.matches(candidates) }
            if (existingEntry != null) {
                // 已在黑名单里再次命中风控：只累加命中次数，不再重复拉黑。
                val updated = existingEntry.copy(hits = existingEntry.hits + 1)
                blocked[existingEntry.identity] = updated
                persist()
                return HitResult(hits = updated.hits, blocked = true, entry = updated)
            }

            val streak = streaks[primaryKey]
                ?: streaks.values.firstOrNull { it.module == moduleName && it.matches(candidates) }
            val hits = (streak?.hits ?: 0) + 1
            val reasonText = kind?.trim().orEmpty()
            if (streak == null) {
                streaks[primaryKey] = Streak(
                    module = moduleName,
                    keys = candidates.toMutableList(),
                    title = title?.trim().orEmpty(),
                    hits = hits,
                    reason = reasonText,
                    updatedAt = System.currentTimeMillis(),
                )
            } else {
                streak.hits = hits
                streak.updatedAt = System.currentTimeMillis()
                if (title?.isNotBlank() == true) streak.title = title.trim()
                if (reasonText.isNotEmpty()) streak.reason = reasonText
            }

            if (hits < HITS_TO_BLOCK) {
                persist()
                return HitResult(hits = hits, blocked = false, entry = null)
            }

            // 达到阈值：移除连续计数，落成黑名单条目。
            streaks.remove(primaryKey)
            streaks.remove("$moduleName|${streak?.keys?.firstOrNull().orEmpty()}")
            val titleText = (title?.trim().orEmpty().ifEmpty { streak?.title.orEmpty() })
            val reason = "连续${HITS_TO_BLOCK}次命中风控" +
                reasonText.takeIf { it.isNotEmpty() }?.let { "（$it）" }.orEmpty()
            val entry = Entry(
                module = moduleName,
                keys = (candidates + (streak?.keys.orEmpty())).distinct().take(MAX_KEYS_PER_ENTRY),
                title = titleText,
                reason = reason.take(MAX_REASON_LENGTH),
                addedAt = System.currentTimeMillis(),
                hits = hits,
                manual = false,
            )
            blocked[entry.identity] = entry
            persist()
            HitResult(hits = hits, blocked = true, entry = entry)
        }
    }

    /**
     * 该任务成功执行了一次，清零连续命中计数。
     *
     * 「连续 3 次」依赖这里：偶发命中被成功打断后重新计数。
     */
    @JvmStatic
    fun recordTaskSucceeded(module: String?, keys: Collection<String>) {
        synchronized(lock) {
            ensureLoaded()
            val moduleName = normalizeModule(module)
            val candidates = normalizeKeys(keys)
            if (candidates.isEmpty()) return
            val removed = streaks.entries.removeAll { (_, streak) ->
                streak.module == moduleName && streak.matches(candidates)
            }
            if (removed) persist()
        }
    }

    /** 手动加入黑名单（用户自己认定某条任务不要跑了）。 */
    @JvmStatic
    fun addManually(
        module: String?,
        taskKey: String?,
        title: String?,
        reason: String? = null,
    ): Boolean {
        return synchronized(lock) {
            ensureLoaded()
            val moduleName = normalizeModule(module)
            val candidates = normalizeKeys(listOfNotNull(taskKey))
            if (candidates.isEmpty()) return false
            val entry = Entry(
                module = moduleName,
                keys = candidates,
                title = title?.trim().orEmpty().ifEmpty { candidates.first() },
                reason = reason?.trim().orEmpty().ifEmpty { "手动添加" }.take(MAX_REASON_LENGTH),
                addedAt = System.currentTimeMillis(),
                hits = 0,
                manual = true,
            )
            blocked[entry.identity] = entry
            persist()
            true
        }
    }

    /** 删除一条黑名单（同时清掉它的连续计数）。 */
    @JvmStatic
    fun remove(entry: Entry): Boolean = synchronized(lock) {
        ensureLoaded()
        val removed = blocked.remove(entry.identity) != null
        streaks.entries.removeAll { (_, streak) ->
            streak.module == entry.module && streak.matches(entry.keys)
        }
        if (removed) persist()
        removed
    }

    /** 清空全部黑名单与连续计数。 */
    @JvmStatic
    fun clearAll(): Boolean = synchronized(lock) {
        ensureLoaded()
        val changed = blocked.isNotEmpty() || streaks.isNotEmpty()
        blocked.clear()
        streaks.clear()
        if (changed) persist()
        changed
    }

    /** 该任务当前攒到第几次连续命中（0 表示没有记录），供 UI 展示。 */
    @JvmStatic
    fun streakHits(module: String?, keys: Collection<String>): Int = synchronized(lock) {
        ensureLoaded()
        val moduleName = normalizeModule(module)
        val candidates = normalizeKeys(keys)
        streaks.values.firstOrNull { it.module == moduleName && it.matches(candidates) }?.hits ?: 0
    }

    // ---------------------------------------------------------------- 内部

    private fun normalizeModule(module: String?): String = LogCatalog.moduleDisplayName(module)

    private fun normalizeKeys(keys: Collection<String>): List<String> =
        keys.mapNotNull { raw -> raw.trim().takeIf { trimmed -> trimmed.isNotEmpty() } }
            .distinct()
            .take(MAX_KEYS_PER_ENTRY)

    private fun Entry.matches(candidates: Collection<String>): Boolean =
        keys.any { it in candidates }

    private fun Streak.matches(candidates: Collection<String>): Boolean =
        keys.any { it in candidates }

    /**
     * 懒加载：第一次访问才读盘。
     *
     * 读失败（文件损坏、存储未就绪）按空名单处理，绝不让黑名单把任务流带崩。
     */
    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        runCatching {
            val text = Files.readFromFile(storeFile())
            if (text.isBlank()) return@runCatching
            val root = JSONObject(text)
            root.optJSONArray("entries")?.let { array ->
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val entry = item.toEntry() ?: continue
                    blocked[entry.identity] = entry
                }
            }
            root.optJSONArray("streaks")?.let { array ->
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val module = item.optString("module").trim()
                    val keys = item.optJSONArray("keys").toStringList()
                    if (module.isEmpty() || keys.isEmpty()) continue
                    streaks["$module|${keys.first()}"] = Streak(
                        module = module,
                        keys = keys.toMutableList(),
                        title = item.optString("title"),
                        hits = item.optInt("hits").coerceAtLeast(0),
                        reason = item.optString("reason"),
                        updatedAt = item.optLong("updatedAt"),
                    )
                }
            }
        }.onFailure {
            Log.printStackTrace("RiskBlacklist", it)
        }
    }

    private fun JSONObject.toEntry(): Entry? {
        val module = optString("module").trim()
        val keys = optJSONArray("keys").toStringList()
        if (module.isEmpty() || keys.isEmpty()) return null
        return Entry(
            module = module,
            keys = keys,
            title = optString("title"),
            reason = optString("reason"),
            addedAt = optLong("addedAt"),
            hits = optInt("hits").coerceAtLeast(0),
            manual = optBoolean("manual"),
        )
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        val result = mutableListOf<String>()
        for (index in 0 until length()) {
            val value = optString(index).trim()
            if (value.isNotEmpty()) result.add(value)
        }
        return result
    }

    /** 全量写盘（结构很小，直接覆盖；先内存后磁盘，写失败不影响本次运行）。 */
    private fun persist() {
        runCatching {
            val root = JSONObject()
            root.put("version", VERSION)
            val entryArray = JSONArray()
            blocked.values.forEach { entry ->
                entryArray.put(
                    JSONObject().apply {
                        put("module", entry.module)
                        put("keys", JSONArray(entry.keys))
                        put("title", entry.title)
                        put("reason", entry.reason)
                        put("addedAt", entry.addedAt)
                        put("hits", entry.hits)
                        put("manual", entry.manual)
                    },
                )
            }
            root.put("entries", entryArray)
            val streakArray = JSONArray()
            streaks.values.forEach { streak ->
                streakArray.put(
                    JSONObject().apply {
                        put("module", streak.module)
                        put("keys", JSONArray(streak.keys))
                        put("title", streak.title)
                        put("hits", streak.hits)
                        put("reason", streak.reason)
                        put("updatedAt", streak.updatedAt)
                    },
                )
            }
            root.put("streaks", streakArray)
            Files.write2File(root.toString(2), storeFile())
        }.onFailure {
            Log.printStackTrace("RiskBlacklist", it)
        }
    }
}
