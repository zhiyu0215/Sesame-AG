package io.github.aoguai.sesameag.util

/**
 * 当前正在执行的细粒度任务上下文。
 *
 * 栈回溯只能定位到「哪个类哪个方法」，而风控日志需要说明「哪个好友 / 哪一条任务」。
 * 由循环体在进入单条处理前 [enter]，退出时 [clear]；线程隔离，不跨线程传递。
 *
 * 协程切线程会让上下文丢失，此时日志退化为 `<unknown>`，不影响主流程。
 */
object TaskScope {

    /** 当前条目上下文；字段都可能为空，日志层统一降级处理。 */
    data class Frame(
        val module: String? = null,
        val itemKey: String? = null,
        val title: String? = null,
    )

    private val holder = ThreadLocal<Frame?>()

    fun current(): Frame? = holder.get()

    /** 进入一条子任务；务必在 finally 里调用 [clear] 或使用 [withFrame]。 */
    fun enter(module: String?, itemKey: String? = null, title: String? = null) {
        holder.set(Frame(module, itemKey, title))
    }

    fun clear() {
        holder.remove()
    }

    /**
     * 在上下文中执行一段逻辑，退出时恢复上一层，避免嵌套循环互相污染。
     */
    fun <T> withFrame(
        module: String?,
        itemKey: String? = null,
        title: String? = null,
        block: () -> T,
    ): T {
        val previous = holder.get()
        holder.set(Frame(module, itemKey, title))
        try {
            return block()
        } finally {
            if (previous == null) holder.remove() else holder.set(previous)
        }
    }

    /** 供日志使用的压缩描述：`itemKey(title)` / `itemKey` / `title`，都没有时返回 null。 */
    fun describe(): String? {
        val frame = holder.get() ?: return null
        val key = frame.itemKey?.takeIf { it.isNotBlank() }
        val title = frame.title?.takeIf { it.isNotBlank() }
        return when {
            key != null && title != null -> "$key($title)"
            key != null -> key
            title != null -> title
            else -> null
        }
    }

    /** 当前模块名，供风控日志的 module 字段使用。 */
    fun module(): String? = holder.get()?.module?.takeIf { it.isNotBlank() }
}
