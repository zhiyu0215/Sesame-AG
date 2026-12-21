package io.github.aoguai.sesameag.util

import java.util.concurrent.ConcurrentHashMap

/**
 * 执行摘要的明细台账。
 *
 * 摘要以前只有「失败 N 条」，看不出是哪个模块、哪一条子任务失败的。
 * 这里按「模块 + 子任务 + 动作」聚合同一类失败，供执行摘要直接列出明细；
 * 只存在内存里，每轮开始由 [TaskRunner][io.github.aoguai.sesameag.task.CoroutineTaskRunner] 清零。
 *
 * 注意：本对象只做统计，不负责写日志。失败本身仍由 `TaskFlow.logFailure` 写进
 * 「全部日志 / 错误日志 / 模块日志」，避免同一条失败被写两遍。
 */
object ExecutionDigest {

    /** 模块级失败的占位标签：整块任务失败但没走到具体子任务时使用。 */
    private const val MODULE_LEVEL_ITEM = "模块级失败"

    /** 明细里最多列出的条数，其余合并成一句「另有 N 类」。 */
    private const val MAX_DETAIL_LINES = 30

    data class Failure(
        val module: String,
        val item: String,
        val action: String,
        val classification: String,
        val code: String,
        val message: String,
        val count: Int = 1,
    )

    private val failures = ConcurrentHashMap<String, Failure>()

    fun reset() {
        failures.clear()
    }

    /**
     * 记录一条失败明细（同类失败只累加次数）。
     *
     * @param module 模块名，可为英文标识（如 `AntFarm`），输出时统一转成中文模块名。
     * @param item 子任务名：好友昵称、任务标题等；为空表示整块模块失败。
     */
    @JvmStatic
    fun recordFailure(
        module: String?,
        item: String? = null,
        action: String? = null,
        classification: String? = null,
        code: String? = null,
        message: String? = null,
    ) {
        val moduleName = LogCatalog.moduleDisplayName(module)
        val itemName = item?.trim()?.takeIf { it.isNotEmpty() } ?: MODULE_LEVEL_ITEM
        val actionName = action?.trim().orEmpty()
        val classificationName = classification?.trim().orEmpty()
        val codeName = code?.trim().orEmpty()
        val messageName = message?.trim().orEmpty().replace('\n', ' ').take(120)
        val key = "$moduleName|$itemName|$actionName|$classificationName|$codeName"
        failures.compute(key) { _, existing ->
            val base = existing ?: Failure(
                module = moduleName,
                item = itemName,
                action = actionName,
                classification = classificationName,
                code = codeName,
                message = messageName,
            )
            base.copy(count = (existing?.count ?: 0) + 1)
        }
    }

    fun hasFailure(): Boolean = failures.isNotEmpty()

    /** 失败明细，按「模块 → 子任务」排序，供摘要逐行输出。 */
    @JvmStatic
    fun failureLines(): List<String> {
        val sorted = failures.values.sortedWith(
            compareBy({ it.module }, { it.item }, { it.action }),
        )
        val lines = sorted.take(MAX_DETAIL_LINES).map { failure ->
            buildString {
                append(failure.module)
                append(" · ")
                append(failure.item)
                if (failure.action.isNotEmpty()) {
                    append("（").append(failure.action).append("）")
                }
                if (failure.classification.isNotEmpty()) {
                    append(" 分类=").append(failure.classification)
                }
                if (failure.code.isNotEmpty()) {
                    append(" code=").append(failure.code)
                }
                if (failure.message.isNotEmpty()) {
                    append(" msg=").append(failure.message)
                }
                if (failure.count > 1) {
                    append(" ×").append(failure.count)
                }
            }
        }.toMutableList()
        if (sorted.size > MAX_DETAIL_LINES) {
            lines.add("另有 ${sorted.size - MAX_DETAIL_LINES} 类失败未展开，详见错误日志")
        }
        return lines
    }
}
