package io.github.aoguai.sesameag.util

import io.github.aoguai.sesameag.hook.AccountSessionCoordinator
import io.github.aoguai.sesameag.hook.AccountSessionIdentity
import io.github.aoguai.sesameag.model.BaseModel
import io.github.aoguai.sesameag.model.CustomSettings
import java.util.LinkedHashMap
import java.util.LinkedHashSet

/**
 * 业务限流（如 1009「当前参与人数过多」）的「今日不再执行」列表。
 *
 * 形态与自动黑名单一致：列表初始为空，只有任务运行中真的被业务限流挡住，
 * 才把**被挡住的那一条具体任务**加进来；日期一变（00:00 后的第一次读写）
 * 整个列表清空，新的一天重新积累。
 *
 * 与 [TaskBlacklist] 刻意分离：黑名单表示"任务本身没有稳定完成闭环"，
 * 这里表示"今天被业务限流挡过，当天不再重试"，语义不同，不可混存。
 *
 * 日期切换采用幂等的 [ensureToday]，只看存储里的 date 字段，
 * 不依赖任何内存标记，因此进程重启后依然安全。
 */
object RiskSkipStore {

    private const val STORE_KEY = "riskSkipToday"
    private const val DATE_KEY = "date"
    private const val MODULES_KEY = "modules"
    private const val TITLES_KEY = "titles"

    /** 界面列表项 id 的分隔符：模块名与任务键各自可能有特殊字符，用控制符最安全。 */
    private const val ID_SEPARATOR = "\u0001"

    private const val UNKNOWN_MODULE = "未知模块"

    /** 单个模块当日最多记录的跳过条目数，避免日志与存储无上限增长。 */
    const val MODULE_CAP = 200

    /** 界面列表的一条记录：哪条链路里的哪条具体任务。 */
    data class Entry(
        val module: String,
        val key: String,
        val title: String,
    ) {
        val id: String get() = module + ID_SEPARATOR + key

        /** 列表展示文案优先用任务标题，没有标题时退回任务键。 */
        val display: String
            get() = when {
                title.isBlank() -> "$module · $key"
                else -> "$module · $title"
            }
    }

    /** 一次读写的快照结果。 */
    data class Summary(
        val date: String,
        val reset: Boolean,
        val cleared: Int,
        val modules: Map<String, Set<String>>,
        val titles: Map<String, Map<String, String>>,
    )

    /** mutate 过程中在内存里改的中间态。 */
    private class State(
        val date: String,
        val sameDay: Boolean,
        val cleared: Int,
        val modules: MutableMap<String, LinkedHashSet<String>>,
        val titles: MutableMap<String, MutableMap<String, String>>,
    )

    private val lock = Any()

    /** 无账号会话时的进程内降级数据，保证本次运行内不会反复撞同一接口。 */
    private var fallbackDate: String = ""
    private val fallbackModules = LinkedHashMap<String, LinkedHashSet<String>>()
    private val fallbackTitles = LinkedHashMap<String, MutableMap<String, String>>()

    /** 已提示过「达到上限」的模块，避免逐条刷日志。 */
    private val capWarned = LinkedHashSet<String>()

    // ------------------------------------------------------------------ 开关

    fun isSkipEnabled(): Boolean =
        runCatching { BaseModel.businessLimitSkipEnabled.value }.getOrNull() ?: true

    // ------------------------------------------------------------------ 读取

    /** 幂等的日期切换：任何入口读之前都保证拿到的是"今天"的列表。 */
    fun ensureToday(): Summary = mutate { }

    /** 某个模块今日已跳过的任务键；调用方在循环外取一次，避免逐条读存储。 */
    fun snapshotToday(moduleName: String?): Set<String> =
        mutate { }.modules[moduleKey(moduleName)].orEmpty()

    fun contains(
        moduleName: String?,
        taskKey: String?,
    ): Boolean {
        val key = itemKey(taskKey) ?: return false
        return snapshotToday(moduleName).contains(key)
    }

    /** 今日全部跳过条目，供设置页列表展示（默认空，运行中逐条增长）。 */
    fun todayEntries(): List<Entry> {
        val summary = mutate { }
        val out = ArrayList<Entry>()
        summary.modules.forEach { (module, keys) ->
            val titles = summary.titles[module].orEmpty()
            keys.forEach { key -> out.add(Entry(module, key, titles[key].orEmpty())) }
        }
        return out
    }

    fun containsEntry(id: String?): Boolean {
        val parsed = parseId(id) ?: return false
        return contains(parsed.first, parsed.second)
    }

    // ------------------------------------------------------------------ 写入

    /**
     * 记录一次业务限流跳过。
     *
     * 返回值只表示"是否新写入记录"，调用方不应据此决定是否跳过：
     * 达到上限后仍会继续跳过，只是不再占用存储。
     */
    fun markSkipped(
        moduleName: String?,
        taskKey: String?,
        title: String? = null,
    ): Boolean {
        val key = itemKey(taskKey) ?: return false
        val module = moduleKey(moduleName)
        val displayTitle = title?.trim().orEmpty()
        var added = false
        var capped = false
        mutate { state ->
            val entries = state.modules.getOrPut(module) { LinkedHashSet() }
            if (entries.contains(key)) return@mutate
            if (entries.size >= MODULE_CAP) {
                capped = true
                return@mutate
            }
            entries.add(key)
            if (displayTitle.isNotEmpty()) {
                state.titles.getOrPut(module) { LinkedHashMap() }[key] = displayTitle
            }
            added = true
        }
        when {
            added -> RiskReport.report(
                result = RiskReport.Result.SKIP_TODAY,
                module = module,
                item = if (displayTitle.isBlank()) key else "$key($displayTitle)",
                note = "已加入今日不再执行列表",
            )
            capped && capWarned.add(module) -> RiskReport.report(
                result = RiskReport.Result.SKIP_TODAY,
                module = module,
                item = key,
                note = "今日记录已达上限 $MODULE_CAP 条，仍继续跳过但不再新增记录",
            )
        }
        return added
    }

    /** 用户取消勾选：今天恢复执行该条任务，下次跑任务会重新尝试。 */
    fun dropEntry(id: String?): Boolean {
        val parsed = parseId(id) ?: return false
        val (module, key) = parsed
        var removed = false
        mutate { state ->
            val entries = state.modules[module] ?: return@mutate
            if (entries.remove(key)) {
                state.titles[module]?.remove(key)
                if (entries.isEmpty()) state.modules.remove(module)
                if (state.titles[module].isNullOrEmpty()) state.titles.remove(module)
                removed = true
            }
        }
        if (removed) {
            RiskReport.report(
                result = RiskReport.Result.RECOVERED,
                module = module,
                item = key,
                note = "已从今日不再执行列表移除，今天会重新尝试",
            )
        }
        return removed
    }

    /** 清空今日列表（界面上的"全部恢复"）。 */
    fun clearToday(): Int {
        var cleared = 0
        mutate { state ->
            cleared = state.modules.values.sumOf { it.size }
            state.modules.clear()
            state.titles.clear()
        }
        if (cleared > 0) {
            RiskReport.report(
                result = RiskReport.Result.RECOVERED,
                note = "已手动清空今日不再执行列表（$cleared 条）",
            )
        }
        return cleared
    }

    // ------------------------------------------------------------------ 工具

    private fun parseId(id: String?): Pair<String, String>? {
        val raw = id?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val index = raw.indexOf(ID_SEPARATOR)
        if (index <= 0 || index >= raw.length - 1) return null
        return raw.substring(0, index) to raw.substring(index + 1)
    }

    private fun resolveModuleId(moduleName: String): String? = runCatching {
        CustomSettings.getModuleId(moduleName)
            ?: CustomSettings.getModuleId(moduleName.replaceFirstChar { it.lowercaseChar() })
    }.getOrNull()

    /** 统一成界面上展示的中文模块名，便于风控中心阅读。 */
    private fun moduleKey(moduleName: String?): String {
        if (moduleName.isNullOrBlank()) return UNKNOWN_MODULE
        val list = runCatching { CustomSettings.getModuleList() }.getOrNull().orEmpty()
        val id = resolveModuleId(moduleName)
        val hit = list.firstOrNull { id != null && it.id == id }
            ?: list.firstOrNull { it.name == moduleName }
        return hit?.name ?: moduleName
    }

    private fun itemKey(taskKey: String?): String? =
        taskKey?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    // ------------------------------------------------------------------ 存储

    private fun mutate(change: (State) -> Unit): Summary = synchronized(lock) {
        val today = TimeUtil.getDateStr2()
        val session = runCatching { AccountSessionCoordinator.currentSession() }.getOrNull()
        if (session == null) return@synchronized mutateFallback(today, change)
        try {
            AccountSessionCoordinator.withCurrentSession(
                AccountSessionIdentity(session.userId, session.sessionEpoch),
            ) {
                val store = UserDataStoreManager.getInstance(session.userId)
                if (store == null) {
                    mutateFallback(today, change)
                } else {
                    val stored = runCatching { store.get(STORE_KEY, Map::class.java) }.getOrNull()
                    val storedDate = stored?.get(DATE_KEY) as? String
                    val sameDay = storedDate == today
                    val state = State(
                        date = today,
                        sameDay = sameDay,
                        cleared = if (storedDate != null && !sameDay) countEntries(readModules(stored)) else 0,
                        modules = LinkedHashMap(),
                        titles = LinkedHashMap(),
                    )
                    if (sameDay) {
                        readModules(stored).forEach { (module, keys) ->
                            state.modules[module] = LinkedHashSet(keys)
                        }
                        readTitles(stored).forEach { (module, titles) ->
                            state.titles[module] = LinkedHashMap(titles)
                        }
                    }
                    val before = fingerprint(state)
                    change(state)
                    val after = fingerprint(state)
                    if (state.modules.isEmpty()) {
                        if (stored != null) runCatching { store.remove(STORE_KEY) }
                    } else if (!sameDay || after != before) {
                        runCatching { store.put(STORE_KEY, payload(state)) }
                    }
                    if (state.cleared > 0) reportReset(state.cleared)
                    toSummary(state)
                }
            }
        } catch (e: Exception) {
            Log.printStackTrace("RiskSkip", "读写今日跳过列表失败，降级为进程内记录", e)
            mutateFallback(today, change)
        }
    }

    private fun mutateFallback(
        today: String,
        change: (State) -> Unit,
    ): Summary {
        if (fallbackDate != today) {
            fallbackModules.clear()
            fallbackTitles.clear()
            capWarned.clear()
            fallbackDate = today
        }
        val state = State(today, true, 0, fallbackModules, fallbackTitles)
        change(state)
        return toSummary(state)
    }

    private fun toSummary(state: State): Summary = Summary(
        date = state.date,
        reset = !state.sameDay && state.cleared > 0,
        cleared = state.cleared,
        modules = state.modules.mapValues { it.value.toSet() },
        titles = state.titles.mapValues { entry -> entry.value.toMap() },
    )

    /** 只用于判断"本次改动是否需要落盘"，因此把标题也纳入比较。 */
    private fun fingerprint(state: State): String = buildString {
        state.modules.forEach { (module, keys) ->
            append(module).append('=').append(keys.joinToString(",")).append(';')
            state.titles[module]?.forEach { (key, title) -> append(key).append(':').append(title).append(',') }
            append('|')
        }
    }

    private fun payload(state: State): Map<String, Any> = linkedMapOf(
        DATE_KEY to state.date,
        MODULES_KEY to state.modules.mapValues { it.value.toList() },
        TITLES_KEY to state.titles.mapValues { entry -> entry.value.toMap() },
    )

    private fun reportReset(cleared: Int) {
        RiskReport.report(
            result = RiskReport.Result.RECOVERED,
            note = "今日跳过列表已重置（清空前 $cleared 条）",
        )
    }

    private fun readModules(stored: Map<*, *>?): Map<String, Set<String>> {
        val raw = stored?.get(MODULES_KEY) as? Map<*, *> ?: return emptyMap()
        val out = LinkedHashMap<String, Set<String>>()
        raw.forEach { (key, value) ->
            val module = key as? String ?: return@forEach
            val keys = (value as? Collection<*>)?.mapNotNull { it as? String } ?: return@forEach
            if (keys.isNotEmpty()) out[module] = keys.toSet()
        }
        return out
    }

    private fun readTitles(stored: Map<*, *>?): Map<String, Map<String, String>> {
        val raw = stored?.get(TITLES_KEY) as? Map<*, *> ?: return emptyMap()
        val out = LinkedHashMap<String, Map<String, String>>()
        raw.forEach outer@{ (key, value) ->
            val module = key as? String ?: return@outer
            val map = value as? Map<*, *> ?: return@outer
            val titles = LinkedHashMap<String, String>()
            map.forEach inner@{ (k, v) ->
                val taskKey = k as? String ?: return@inner
                val title = v as? String ?: return@inner
                titles[taskKey] = title
            }
            if (titles.isNotEmpty()) out[module] = titles
        }
        return out
    }

    private fun countEntries(modules: Map<String, Set<String>>): Int = modules.values.sumOf { it.size }
}
