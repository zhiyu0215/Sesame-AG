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

    /** 单个模块当日最多记录的跳过条目数，避免日志与存储无上限增长。 */
    const val MODULE_CAP = 200

    private const val UNKNOWN_MODULE = "未知模块"

    /** 一次读写的快照结果。 */
    data class Summary(
        val date: String,
        val reset: Boolean,
        val cleared: Int,
        val modules: Map<String, Set<String>>,
    )

    private val lock = Any()

    /** 无账号会话时的进程内降级数据，保证本次运行内不会反复撞同一接口。 */
    private val fallbackModules = LinkedHashMap<String, MutableSet<String>>()
    private var fallbackDate: String = ""

    /** 已提示过「达到上限」的模块，避免逐条刷日志。 */
    private val capWarned = LinkedHashSet<String>()

    // ------------------------------------------------------------------ 开关

    fun isBusinessLimitSkipEnabled(): Boolean =
        runCatching { BaseModel.businessLimitSkipEnabled.value }.getOrNull() ?: true

    /** 勾选表示允许该模块自动跳过；未勾选维持原有暂停行为。 */
    fun isModuleEnabledForSkip(moduleName: String?): Boolean {
        if (!isBusinessLimitSkipEnabled()) return false
        if (moduleName.isNullOrBlank()) return false
        val selected = runCatching { BaseModel.businessLimitSkipModules.value }
            .getOrNull()
            ?.filterNotNull()
            ?.toSet()
            .orEmpty()
        if (selected.isEmpty()) return false
        val moduleId = resolveModuleId(moduleName)
        if (moduleId != null && selected.contains(moduleId)) return true
        return selected.any { it.equals(moduleName, ignoreCase = true) }
    }

    // ------------------------------------------------------------------ 工具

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

    // ------------------------------------------------------------------ 读取

    /** 幂等的日期切换：任何入口读之前都保证拿到的是"今天"的列表。 */
    fun ensureToday(): Summary = mutate { }

    /** 某个模块今日已跳过的条目键；调用方在循环外取一次，避免逐条读存储。 */
    fun snapshotToday(moduleName: String?): Set<String> =
        mutate { }.modules[moduleKey(moduleName)].orEmpty()

    fun contains(moduleName: String?, taskKey: String?): Boolean {
        val key = itemKey(taskKey) ?: return false
        return snapshotToday(moduleName).contains(key)
    }

    // ------------------------------------------------------------------ 写入

    /**
     * 记录一次业务限流跳过。
     *
     * 返回值只表示"是否新写入记录"，调用方不应据此决定是否跳过：
     * 达到上限后仍会继续跳过，只是不再占用存储。
     */
    fun markSkipped(moduleName: String?, taskKey: String?, title: String? = null): Boolean {
        val key = itemKey(taskKey) ?: return false
        val module = moduleKey(moduleName)
        var added = false
        var capped = false
        mutate { modules ->
            val entries = modules.getOrPut(module) { LinkedHashSet() }
            if (entries.contains(key)) return@mutate
            if (entries.size >= MODULE_CAP) {
                capped = true
                return@mutate
            }
            entries.add(key)
            added = true
        }
        when {
            added -> RiskReport.report(
                result = RiskReport.Result.SKIP_TODAY,
                module = module,
                item = if (title.isNullOrBlank()) key else "$key($title)",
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

    // ------------------------------------------------------------------ 存储

    private fun mutate(change: (MutableMap<String, MutableSet<String>>) -> Unit): Summary = synchronized(lock) {
        val today = TimeUtil.getDateStr2()
        val session = runCatching { AccountSessionCoordinator.currentSession() }.getOrNull()
        if (session == null) {
            mutateFallback(today, change)
        } else {
            try {
                AccountSessionCoordinator.withCurrentSession(
                    AccountSessionIdentity(session.userId, session.sessionEpoch),
                ) {
                    val store = UserDataStoreManager.getInstance(session.userId)
                    if (store == null) {
                        mutateFallback(today, change)
                    } else {
                        val stored = runCatching { store.get(STORE_KEY, Map::class.java) }.getOrNull()
                        applyChange(
                            stored = stored,
                            today = today,
                            change = change,
                            persist = { payload -> store.put(STORE_KEY, payload) },
                            clear = { runCatching { store.remove(STORE_KEY) } },
                        )
                    }
                }
            } catch (e: Exception) {
                Log.printStackTrace("RiskSkip", "读写今日跳过列表失败，降级为进程内记录", e)
                mutateFallback(today, change)
            }
        }
    }

    /**
     * 真正的读改写：日期不一致即视为昨日数据整体丢弃，因此天然幂等，
     * 进程重启后再次调用也只会做一次"已经是今天"的空判断。
     */
    private fun applyChange(
        stored: Map<*, *>?,
        today: String,
        change: (MutableMap<String, MutableSet<String>>) -> Unit,
        persist: (Map<String, Any>) -> Unit,
        clear: () -> Unit,
    ): Summary {
        val storedDate = stored?.get(DATE_KEY) as? String
        val sameDay = storedDate == today
        val previous = if (sameDay) readModules(stored) else emptyMap()
        val cleared = if (storedDate != null && !sameDay) countEntries(previous) else 0
        val modules = LinkedHashMap<String, MutableSet<String>>()
        previous.forEach { (module, keys) -> modules[module] = LinkedHashSet(keys) }
        val before = modules.mapValues { it.value.toSet() }
        change(modules)
        val after = modules.mapValues { it.value.toSet() }
        if (modules.isEmpty()) {
            if (stored != null) clear()
        } else if (!sameDay || after != before) {
            val payload = LinkedHashMap<String, Any>()
            payload[DATE_KEY] = today
            payload[MODULES_KEY] = modules.mapValues { it.value.toList() }
            persist(payload)
        }
        if (cleared > 0) {
            RiskReport.report(
                result = RiskReport.Result.RECOVERED,
                note = "今日跳过列表已重置（清空前 $cleared 条）",
            )
        }
        return Summary(today, storedDate != null && !sameDay, cleared, after)
    }

    private fun mutateFallback(
        today: String,
        change: (MutableMap<String, MutableSet<String>>) -> Unit,
    ): Summary {
        if (fallbackDate != today) {
            fallbackModules.clear()
            capWarned.clear()
            fallbackDate = today
        }
        change(fallbackModules)
        return Summary(today, false, 0, fallbackModules.mapValues { it.value.toSet() })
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

    private fun countEntries(modules: Map<String, Set<String>>): Int = modules.values.sumOf { it.size }
}
