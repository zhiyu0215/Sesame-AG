package io.github.aoguai.sesameag.util

/**
 * 风控中心统一上报入口。
 *
 * 所有风控 / 限流 / 验证码事件都走这里，保证每一行都带有「处理结果」，
 * 便于在日志中心的「风控中心」页直接判断本次事件是怎么被处理的：
 *
 * ```
 * [风控]: result=SKIP_TODAY(跳过并加入今日不再执行) module=蚂蚁森林 rpc=AntForestRpcCall.transferEnergy
 *   code=1009 msg=当前参与人数过多 caller=AntForest.transferEnergy:4264 item=userId:2088***(给好友浇水)
 *   note=已加入今日不再执行列表
 * ```
 *
 * 注意：本类不抛异常，任何字段缺失都降级为 [UNKNOWN]，避免日志影响主流程。
 */
object RiskReport {

    const val UNKNOWN = "<unknown>"

    /** 单行日志内各字段的最大长度，防止完整 JSON 响应把日志撑爆。 */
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
        SKIP_TODAY("跳过并加入今日不再执行", true),
        PAUSED("已暂停（风控拦截）", true),
        RECOVERED("已恢复执行", false),
    }

    /**
     * 上报一次风控事件。
     *
     * @param module 模块名；默认取 [TaskScope] 当前上下文
     * @param item 具体子任务；默认取 [TaskScope] 当前上下文
     * @param caller 调用点；默认现场栈回溯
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
                caller = caller ?: TaskRiskTrace.caller(),
            )
        }.getOrElse { error ->
            "result=${result.name} note=日志组装异常 ${error.javaClass.simpleName}"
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
        append("result=").append(result.name)
        append("(").append(result.displayName).append(')')
        append(" module=").append(field(module))
        append(" rpc=").append(field(rpc))
        append(" code=").append(field(code))
        append(" msg=").append(field(message))
        append(" caller=").append(field(caller))
        append(" item=").append(field(item))
        append(" note=").append(field(note))
    }

    /** 字段归一化：空值降级、换行转义、超长截断。 */
    private fun field(value: String?): String {
        val trimmed = value?.trim()
        if (trimmed.isNullOrEmpty() || trimmed == UNKNOWN) {
            return UNKNOWN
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
