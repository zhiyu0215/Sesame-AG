package io.github.aoguai.sesameag.util

import io.github.aoguai.sesameag.BuildConfig

/**
 * 风控中心统一上报入口。
 *
 * 所有风控 / 限流 / 验证码事件都走这里，保证每一行都带有「处理结果」，
 * 便于在日志中心的「风控中心」页直接判断本次事件是怎么被处理的。
 *
 * 输出为**一条中文日志**，字段之间用 `｜` 分隔，缺失的字段整段省略，不再出现 `xxx=<unknown>`：
 *
 * ```
 * 结果：跳过该任务，继续下一条 ｜ 模块：会员 ｜ 代码：1009 ｜ 内容：为了保障您的操作安全，请进行验证后继续。 ｜ 任务：每日合美食得红包
 * ```
 *
 * 说明：
 * - 保持单行是为了配合日志查看器按物理行切分（每条一个条目），多行会被拆成没有时间戳的碎片；
 * - `接口`（RPC 方法名）与 `调用`（栈定位）只在 debug 构建输出，发布版不显示这些排查信息；
 * - 本类不抛异常，任何字段缺失都跳过，避免日志影响主流程。
 */
object RiskReport {

    const val UNKNOWN = "<unknown>"

    /** 字段分隔符：全角竖线，比英文 `|` 更容易看出断句。 */
    private const val SEPARATOR = " ｜ "

    /** 单字段最大长度，防止完整 JSON 响应把日志撑爆。 */
    private const val MAX_FIELD_LENGTH = 160

    /**
     * 处理结果词表。
     *
     * @param recordToOverview 是否额外写一条「全部日志」。风控中心自身记录全部结果，
     *        但只有需要用户注意的事件才值得进总览，避免刷屏。
     */
    enum class Result(val displayName: String, val recordToOverview: Boolean) {
        /** 命中但还没出结果：保证「所有风控都进日志」，再等后续一条终态记录。 */
        DETECTED("已命中，自动处理中", false),
        AUTO_VERIFIED("自动验证通过", false),
        VERIFY_FAILED("自动验证失败", false),
        MANUAL_REQUIRED("需人工处理", true),
        SKIP_TASK("跳过该任务，继续下一条", true),
        PAUSED("已暂停（风控拦截）", true),
    }

    /**
     * 上报一次风控事件。
     *
     * @param module 模块名；默认取 [TaskScope] 当前上下文
     * @param item 具体子任务；默认取 [TaskScope] 当前上下文
     * @param caller 调用点；默认现场栈回溯（仅 debug 构建输出）
     */
    @JvmStatic
    @JvmOverloads
    fun report(
        result: Result,
        module: String? = null,
        rpc: String? = null,
        code: String? = null,
        message: String? = null,
        item: String? = null,
        note: String? = null,
        caller: String? = null,
    ) {
        val line = runCatching {
            buildLine(
                result = result,
                module = module ?: TaskScope.module(),
                rpc = rpc,
                code = code,
                message = message,
                item = item ?: TaskScope.describe(),
                note = note,
                // 发布版不输出调用栈，也就不必承担抓栈的开销。
                caller = if (BuildConfig.DEBUG) caller ?: TaskRiskTrace.caller() else caller,
            )
        }.getOrElse { error ->
            "结果：${result.displayName}${SEPARATOR}说明：日志组装异常 ${error.javaClass.simpleName}"
        }

        Log.risk(line)
        if (result.recordToOverview) {
            Log.record(line)
        }
    }

    /** 组装单行内容；公开供测试与特殊场景直接使用。 */
    fun buildLine(
        result: Result,
        module: String?,
        rpc: String?,
        code: String?,
        message: String?,
        item: String?,
        note: String?,
        caller: String?,
    ): String = buildString {
        fun appendField(label: String, value: String?) {
            val text = field(value) ?: return
            if (isNotEmpty()) append(SEPARATOR)
            append(label).append('：').append(text)
        }

        // 顺序按「怎么处理的 → 哪个模块 → 报了什么错 → 是哪个任务」排列，
        // 和业务日志里「模块[任务]#结论」的阅读习惯保持一致。
        appendField("结果", result.displayName)
        appendField("模块", module)
        appendField("代码", code)
        appendField("内容", message)
        appendField("任务", item)
        appendField("说明", trimNote(note, result.displayName))

        if (BuildConfig.DEBUG) {
            appendField("接口", rpc)
            appendField("调用", caller)
        }
    }

    /**
     * 说明字段去重。
     *
     * 调用方常把结论一起写进 note（如「命中风控，跳过该任务并继续下一条」），
     * 与「结果」字段重复。这里按中文标点分段，丢掉与结论几乎逐字重合的段落，
     * 只保留像「命中风控」「业务限流」这类真正额外的信息；全部重合时整段省略。
     */
    private fun trimNote(note: String?, resultText: String): String? {
        val raw = note?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val resultChars = resultText.filter { it.isLetterOrDigit() }.toSet()
        if (resultChars.isEmpty()) return raw
        val kept = raw
            .split('，', ',', '。', '；', ';', '、', '|')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filterNot { part ->
                val chars = part.filter { it.isLetterOrDigit() }
                // 90% 以上的字都出现在结论里，视为同一句话的另一种说法。
                chars.isNotEmpty() && chars.count { it in resultChars }.toDouble() / chars.size >= 0.9
            }
        return kept.joinToString("，").ifEmpty { null }
    }

    /**
     * 字段归一化：空值/未知值返回 null（调用方整段省略）、换行转义、超长截断。
     */
    private fun field(value: String?): String? {
        val trimmed = value?.trim()
        if (trimmed.isNullOrEmpty() || trimmed == UNKNOWN) {
            return null
        }
        val singleLine = trimmed
            .replace("\r\n", " ")
            .replace('\r', ' ')
            .replace('\n', ' ')
        return if (singleLine.length > MAX_FIELD_LENGTH) {
            singleLine.take(MAX_FIELD_LENGTH) + "…"
        } else {
            singleLine
        }
    }
}
