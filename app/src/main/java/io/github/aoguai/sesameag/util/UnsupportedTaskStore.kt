package io.github.aoguai.sesameag.util

import io.github.aoguai.sesameag.hook.AccountSessionCoordinator
import io.github.aoguai.sesameag.hook.AccountSessionIdentity
import io.github.aoguai.sesameag.model.BaseModel
import io.github.aoguai.sesameag.model.CustomSettings
import io.github.aoguai.sesameag.util.maps.UserMap
import java.util.LinkedHashMap
import java.util.LinkedHashSet

/**
 * 「无法自动完成的任务」长期黑名单。
 *
 * 语义：任务本身的接口已经不可用（典型是 400000040「不支持rpc调用」），
 * 无论怎么重试都不会成功，只会反复请求同一个接口、白白增加风控暴露面。
 * 因此命中一次的**具体任务**会被长期记住，之后每次执行都直接跳过。
 *
 * 与另外两份存储的区别（不要混用）：
 * - [TaskBlacklist] 的 DEFAULT_BLACKLIST：代码里写死的默认项，改配置才变；
 * - `TaskBlacklist` 的当日自动黑名单：每天 00:00 清空，适合临时失败；
 * - [RiskSkipStore]：今天被业务限流（1009）挡过，次日重试；
 * - 本对象：接口层面的"永远做不了"，长期有效。
 *
 * 长期名单必须可逆：设置页里取消勾选就把它从名单移除（[dropEntry]）。
 * 读取走内存快照，`TaskBlacklist.findMatch` 会在每个任务上调用，不能每次都读存储。
 */
object UnsupportedTaskStore {

    private const val STORE_KEY = "unsupportedTaskPermanent"
    private const val MODULES_KEY = "modules"
    private const val TITLES_KEY = "titles"
    private const val META_KEY = "metas"

    /** 列表项 id 的分隔符：模块名与任务键都可能有特殊字符，用控制符最安全。 */
    private const val ID_SEPARATOR = "\u0001"

    private const val UNKNOWN_MODULE = "未知模块"

    /** 单个模块最多记录的条目数，防止日志与存储无上限增长。 */
    const val MODULE_CAP = 300

    data class Entry(
        val module: String,
        val key: String,
        val title: String,
        val meta: String,
    ) {
        val id: String get() = module + ID_SEPARATOR + key

        val display: String
            get() = when {
                title.isBlank() -> "$module · $key"
                else -> "$module · $title"
            }
    }

    private val lock = Any()

    /** 内存快照：首次访问时从存储加载，写入后同步更新，避免逐条任务读存储。 */
    private var loadedUserId: String? = null
    private var loaded = false
    private val modules = LinkedHashMap<String, LinkedHashSet<String>>()
    private val titles = LinkedHashMap<String, MutableMap<String, String>>()
    private val metas = LinkedHashMap<String, MutableMap<String, String>>()

    /** 已提示过「达到上限」的模块，避免逐条刷日志。 */
    private val capWarned = LinkedHashSet<String>()

    // ------------------------------------------------------------------ 读取

    /** 某个模块的长期名单键集合；调用方在循环外取一次。 */
    fun snapshotKeys(moduleName: String?): Set<String> {
        ensureLoaded()
        val module = moduleKey(moduleName)
        synchronized(lock) { return modules[module]?.toSet().orEmpty() }
    }

    fun contains(
        moduleName: String?,
        taskKey: String?,
    ): Boolean {
        val key = itemKey(taskKey) ?: return false
        return snapshotKeys(moduleName).contains(key)
    }

    fun containsEntry(id: String?): Boolean {
        val parsed = parseId(id) ?: return false
        return contains(parsed.first, parsed.second)
    }

    /** 全部条目，供设置页列表展示。 */
    fun entries(): List<Entry> {
        ensureLoaded()
        val out = ArrayList<Entry>()
        synchronized(lock) {
            modules.forEach { (module, keys) ->
                val moduleTitles = titles[module].orEmpty()
                val moduleMetas = metas[module].orEmpty()
                keys.forEach { key ->
                    out.add(
                        Entry(
                            module = module,
                            key = key,
                            title = moduleTitles[key].orEmpty(),
                            meta = moduleMetas[key].orEmpty(),
                        ),
                    )
                }
            }
        }
        return out
    }

    fun size(): Int = entries().size

    // ------------------------------------------------------------------ 写入

    /**
     * 记入长期名单。
     *
     * @param reason 命中的原因（如「不支持rpc调用」）
     * @param detail 原始报错/rpc/场景等细节，写进黑名单日志，方便事后判断要不要手工放行
     */
    fun record(
        moduleName: String?,
        taskKey: String?,
        title: String? = null,
        reason: String,
        detail: String? = null,
        rpc: String? = null,
        code: String? = null,
    ): Boolean {
        if (!isEnabled()) return false
        val key = itemKey(taskKey) ?: return false
        val module = moduleKey(moduleName)
        val displayTitle = title?.trim().orEmpty()
        val meta = buildString {
            append("原因=").append(reason)
            if (!code.isNullOrBlank()) append(" code=").append(code)
            if (!rpc.isNullOrBlank()) append(" rpc=").append(rpc)
            if (!detail.isNullOrBlank()) append(" 详情=").append(detail)
            append(" 加入时间=").append(TimeUtil.getCommonDate(System.currentTimeMillis()))
        }
        ensureLoaded()
        var added = false
        var capped = false
        synchronized(lock) {
            val keys = modules.getOrPut(module) { LinkedHashSet() }
            if (keys.contains(key)) return@synchronized
            if (keys.size >= MODULE_CAP) {
                capped = true
                return@synchronized
            }
            keys.add(key)
            if (displayTitle.isNotEmpty()) titles.getOrPut(module) { LinkedHashMap() }[key] = displayTitle
            metas.getOrPut(module) { LinkedHashMap() }[key] = meta
            added = true
        }
        when {
            added -> {
                persist()
                Log.blacklist(
                    buildString {
                        append("➕ ").append(module).append(" | ").append(displayTitle.ifBlank { key })
                        append(" | 原因=").append(reason)
                        if (!code.isNullOrBlank()) append(" | code=").append(code)
                        if (!rpc.isNullOrBlank()) append(" | rpc=").append(rpc)
                        if (!detail.isNullOrBlank()) append(" | ").append(detail.take(120))
                    },
                )
            }

            capped && capWarned.add(module) -> {
                Log.blacklist("⚠️ $module 长期黑名单已达上限 $MODULE_CAP 条，仍会跳过但不再新增")
            }
        }
        return added
    }

    /** 用户取消勾选：从长期名单移除，下次执行会重新尝试。 */
    fun dropEntry(id: String?): Boolean {
        val parsed = parseId(id) ?: return false
        val (module, key) = parsed
        ensureLoaded()
        var removed = false
        var title = ""
        synchronized(lock) {
            val keys = modules[module] ?: return@synchronized
            if (keys.remove(key)) {
                title = titles[module]?.remove(key).orEmpty()
                metas[module]?.remove(key)
                if (keys.isEmpty()) modules.remove(module)
                if (titles[module].isNullOrEmpty()) titles.remove(module)
                if (metas[module].isNullOrEmpty()) metas.remove(module)
                removed = true
            }
        }
        if (removed) {
            persist()
            Log.blacklist(
                "➖ 移出长期黑名单 | 模块=$module | 任务=${title.ifBlank { key }} | 任务键=$key | " +
                    "处理结果=下次执行会重新尝试该任务",
            )
        }
        return removed
    }

    /** 清空全部长期名单（设置页的「全部恢复」）。 */
    fun clearAll(): Int {
        ensureLoaded()
        var cleared = 0
        synchronized(lock) {
            cleared = modules.values.sumOf { it.size }
            modules.clear()
            titles.clear()
            metas.clear()
        }
        if (cleared > 0) {
            persist()
            Log.blacklist("🧹 已手动清空长期黑名单（$cleared 条），下次执行会重新尝试这些任务")
        }
        return cleared
    }

    // ------------------------------------------------------------------ 开关

    fun isEnabled(): Boolean =
        runCatching { BaseModel.unsupportedTaskSkipEnabled.value }.getOrNull() ?: true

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

    /** 统一成界面上展示的中文模块名。 */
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

    /** 首次访问或账号切换时加载一次；进程内后续全部走内存快照。 */
    private fun ensureLoaded() {
        val userId = resolveUserId()
        synchronized(lock) {
            if (loaded && loadedUserId == userId) return
            modules.clear()
            titles.clear()
            metas.clear()
            capWarned.clear()
            loadedUserId = userId
            loaded = true
            val stored = readStored(userId)
            if (stored != null) {
                readModules(stored).forEach { (module, keys) ->
                    modules[module] = LinkedHashSet(keys)
                }
                readStringMap(stored, TITLES_KEY).forEach { (module, entry) ->
                    titles[module] = LinkedHashMap(entry)
                }
                readStringMap(stored, META_KEY).forEach { (module, entry) ->
                    metas[module] = LinkedHashMap(entry)
                }
            }
        }
    }

    /**
     * 当前账号：优先活会话（任务实际运行的宿主进程），
     * 其次持久化会话，最后是界面里选中的账号。
     *
     * 不能只看活会话：设置页运行在模块自己的进程里，那里没有活会话，
     * 只看活会话会把"已经在运行期记下的名单"读成空表，表现就是日志有、列表没有。
     */
    private fun resolveUserId(): String? = runCatching {
        AccountSessionCoordinator.currentSession()?.userId
            ?: AccountSessionCoordinator.currentOrPersistedSessionIdentity()?.userId
            ?: UserMap.currentUid
    }.getOrNull()

    private fun readStored(userId: String?): Map<*, *>? {
        if (userId.isNullOrBlank()) return null
        return runCatching {
            val live = AccountSessionCoordinator.currentSession()
            if (live != null) {
                AccountSessionCoordinator.withCurrentSession(
                    AccountSessionIdentity(live.userId, live.sessionEpoch),
                ) {
                    UserDataStoreManager.getInstance(live.userId)?.get(STORE_KEY, Map::class.java) as? Map<*, *>
                }
            } else {
                UserDataStoreManager.getInstance(userId)?.get(STORE_KEY, Map::class.java) as? Map<*, *>
            }
        }.getOrNull()
    }

    /** 把内存快照写回存储；失败只记日志，内存快照继续生效（本次运行内不会反复撞同一接口）。 */
    private fun persist() {
        val userId = resolveUserId()
        if (userId.isNullOrBlank()) return
        val payload = synchronized(lock) {
            linkedMapOf<String, Any>(
                MODULES_KEY to modules.mapValues { entry -> entry.value.toList() },
                TITLES_KEY to titles.mapValues { entry -> entry.value.toMap() },
                META_KEY to metas.mapValues { entry -> entry.value.toMap() },
            )
        }
        runCatching {
            val live = AccountSessionCoordinator.currentSession()
            if (live != null) {
                AccountSessionCoordinator.withCurrentSession(
                    AccountSessionIdentity(live.userId, live.sessionEpoch),
                ) {
                    writePayload(live.userId, payload)
                }
            } else {
                // 设置页进程里取消勾选/清空也要能写回，否则一重启改动就丢了。
                writePayload(userId, payload)
            }
        }.onFailure { e ->
            Log.printStackTrace(TAG, "保存长期黑名单失败，本次运行仍按内存记录跳过", e)
        }
    }

    private fun writePayload(
        userId: String,
        payload: Map<String, Any>,
    ) {
        val store = UserDataStoreManager.getInstance(userId) ?: return
        if ((payload[MODULES_KEY] as? Map<*, *>)?.isEmpty() == true) {
            store.remove(STORE_KEY)
        } else {
            store.put(STORE_KEY, payload)
        }
    }

    private fun readModules(stored: Map<*, *>): Map<String, Set<String>> {
        val raw = stored[MODULES_KEY] as? Map<*, *> ?: return emptyMap()
        val out = LinkedHashMap<String, Set<String>>()
        raw.forEach { (module, entries) ->
            if (module is String && entries is Collection<*>) {
                out[module] = entries.filterIsInstance<String>().toSet()
            }
        }
        return out
    }

    private fun readStringMap(
        stored: Map<*, *>,
        key: String,
    ): Map<String, Map<String, String>> {
        val raw = stored[key] as? Map<*, *> ?: return emptyMap()
        val out = LinkedHashMap<String, Map<String, String>>()
        raw.forEach { (module, entry) ->
            if (module is String && entry is Map<*, *>) {
                val values = LinkedHashMap<String, String>()
                entry.forEach { (k, v) ->
                    if (k is String && v is String) values[k] = v
                }
                out[module] = values
            }
        }
        return out
    }

    private const val TAG = "UnsupportedTask"
}
