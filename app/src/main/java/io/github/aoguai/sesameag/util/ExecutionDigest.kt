package io.github.aoguai.sesameag.util

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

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

    /** 圈码 ①…⑳，超过 20 条退回「数字.」。 */
    private val CIRCLED_NUMBERS = "①②③④⑤⑥⑦⑧⑨⑩⑪⑫⑬⑭⑮⑯⑰⑱⑲⑳"

    /** 明细项之间的分隔符，全角竖线比逗号更不容易和正文标点混淆。 */
    private const val ITEM_SEPARATOR = " ｜ "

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

    /** 本轮的非失败说明（如「登录态未就绪，本轮延后」），与失败明细并列在同一行输出。 */
    private val roundNotes = CopyOnWriteArrayList<String>()

    fun reset() {
        failures.clear()
        roundNotes.clear()
    }

    /** 本轮因宿主登录态未就绪整轮延后：不是任务失败，单独记一条说明。 */
    @JvmStatic
    fun recordRoundDeferred(detail: String, delaySeconds: Long) {
        roundNotes.add("登录态未就绪（$detail），本轮未执行任何任务，${delaySeconds} 秒后重试")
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

    /**
     * 失败明细整合成**一整行**，供摘要只写一条日志。
     *
     * 以前每种失败各占一行，失败一多摘要就变成一大片，很难一眼看完；
     * 现在改为编号并列：`失败详情：①会员·抓大鹅（领取），失败代码1002，失败原因该版本未适配 ｜ ②…`
     *
     * 返回 null 表示本轮没有失败，调用方无需输出。
     */
    @JvmStatic
    fun summaryLine(): String? {
        val note = roundNotes.joinToString(ITEM_SEPARATOR)
        if (failures.isEmpty()) return note.ifEmpty { null }
        val sorted = failures.values.sortedWith(
            compareBy({ it.module }, { it.item }, { it.action }),
        )
        val body = sorted.take(MAX_DETAIL_LINES).mapIndexed { index, failure ->
            buildString {
                append(numberMark(index))
                append(failure.module)
                append("·")
                append(failure.item)
                if (failure.action.isNotEmpty()) {
                    append("（").append(failure.action).append("）")
                }
                if (failure.code.isNotEmpty()) {
                    append("，失败代码").append(failure.code)
                }
                if (failure.message.isNotEmpty()) {
                    append("，失败原因").append(failure.message)
                }
                if (failure.count > 1) {
                    append("，共").append(failure.count).append("次")
                }
            }
        }.joinToString(ITEM_SEPARATOR)
        val tail = if (sorted.size > MAX_DETAIL_LINES) {
            "（另有 ${sorted.size - MAX_DETAIL_LINES} 类失败未展开，详见错误日志）"
        } else {
            ""
        }
        return if (note.isEmpty()) "失败详情：$body$tail" else "$note${ITEM_SEPARATOR}失败详情：$body$tail"
    }

    /** 第 index 项（从 0 开始）的编号：①…⑳，超出后用「21.」。 */
    private fun numberMark(index: Int): String =
        if (index < CIRCLED_NUMBERS.length) {
            CIRCLED_NUMBERS[index].toString()
        } else {
            "${index + 1}."
        }
}
