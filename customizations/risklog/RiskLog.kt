package io.github.aoguai.sesameag.util

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 风控类型：覆盖模块运行中会遇到的全部风控/验证形态。
 */
enum class RiskKind(val label: String) {
    /** 滑块 / 拼图验证（含已自动通过的情况）。 */
    SLIDER_CAPTCHA("滑块/拼图验证"),

    /** “人气太旺啦”等访问频次限制。 */
    AD_TRAFFIC("人气太旺啦"),

    /** 访问被拒绝 / 访问受限等硬拦截。 */
    ACCESS_DENIED("访问被拒绝"),

    /** 需要验证 / 保障你的正常访问 等验证提示。 */
    VERIFY_REQUIRED("需要验证"),

    /** 其它未归类的风控命中。 */
    OTHER("其它风控"),
}

/**
 * 风控日志统一出口。
 *
 * 所有风控/验证命中都经 [record] 写入独立的 risk 通道（日志中心-技术排障-风控日志），
 * 不与业务日志、错误日志掺杂。每条记录都带：
 * - 模块名 + 具体功能名（两级上下文，由任务流执行期间压栈提供）
 * - 风控类型与处理结果（是否已自动通过）
 * - 触发来源（RPC 方法 / 验证 Hook / 页面路径）
 */
object RiskLog {
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    /** 业务上下文栈：模块名 + 功能名。 */
    private val contextStack = ThreadLocal.withInitial { ArrayDeque<RiskContext>() }

    data class RiskContext(
        val module: String,
        val flow: String,
    )

    /** 进入某个模块的具体功能，返回可用于关闭的句柄。 */
    fun enterFlow(module: String, flow: String): AutoCloseable {
        val stack = contextStack.get()
        stack.addLast(RiskContext(module, flow))
        return AutoCloseable {
            val current = contextStack.get()
            if (current.isNotEmpty()) {
                current.removeLast()
            }
        }
    }

    /** 当前正在执行的“模块 / 功能”，无上下文时返回 null。 */
    @JvmStatic
    fun currentContext(): RiskContext? = contextStack.get().lastOrNull()

    /**
     * 记录一次风控命中。
     *
     * @param kind 风控类型
     * @param source 触发来源，例如 RPC 方法名、验证 Hook、页面路径
     * @param handled 处理结果，例如“已自动通过”“已暂停模块执行”
     * @param detail 原始响应等补充线索
     */
    @JvmStatic
    @JvmOverloads
    fun record(
        kind: RiskKind,
        source: String,
        handled: String? = null,
        detail: String? = null,
        module: String? = null,
        flow: String? = null,
    ) {
        val context = currentContext()
        val moduleName = module ?: context?.module ?: "未知模块"
        val flowName = flow ?: context?.flow ?: "未知功能"
        val builder = StringBuilder()
        builder.append("[").append(timeFormat.format(Date())).append("] ")
        builder.append("⚠️ 风控命中 | ").append(kind.label)
        builder.append(" | 模块=").append(moduleName)
        builder.append(" | 功能=").append(flowName)
        builder.append(" | 来源=").append(source.ifBlank { "未标注" })
        if (!handled.isNullOrBlank()) {
            builder.append(" | 处理=").append(handled)
        }
        if (!detail.isNullOrBlank()) {
            builder.append(" | 详情=").append(detail.take(300))
        }
        Log.risk(builder.toString())
    }
}
