package io.github.aoguai.sesameag.util

/**
 * 风控日志聚合器。
 *
 * 目的：当目标应用出现「滑块/拼图验证」或「人气太旺啦（服务端限流）」时，
 * 把当时正在执行的【模块 + 功能】单独落盘到「风控日志」通道，
 * 便于定位是哪个功能触发的风控，从而手动关闭该功能规避风险。
 *
 * 该通道不与其它日志掺杂：LogChannel.RISK_CONTROL 不参与 mirrorToRecord，
 * 因此不会进入「全部日志」，只出现在「日志中心 - 技术排障 - 风控日志」。
 */
object RiskControlMonitor {

    private const val KIND_CAPTCHA = "滑块/拼图验证"
    private const val KIND_RATE_LIMIT = "限流(人气太旺啦)"
    private const val KIND_BLOCKED = "风控拦截"

    /** 兜底检索的节流窗口：同一提示 30 秒内只补记一次，避免刷屏。 */
    private const val FALLBACK_THROTTLE_MS = 30_000L

    /** 服务端限流类提示：典型的 1009「人气太旺啦」 */
    private val rateLimitKeywords = listOf(
        "人气太旺",
        "人数过多",
        "太火爆",
        "流量过大",
        "请求太频繁",
    )

    /** 验证码类提示 */
    private val captchaKeywords = listOf(
        "需要验证",
        "需要驗證",
        "进行验证",
        "進行驗證",
        "滑块",
        "滑塊",
        "验证码",
        "驗證碼",
        "captcha",
        "保障你的正常存取",
        "保障你的正常访问",
    )

    @Volatile
    private var lastModule: String = ""

    @Volatile
    private var lastAction: String = ""

    @Volatile
    private var fallbackKey: Int = 0

    @Volatile
    private var fallbackAtMs: Long = 0L

    /**
     * 记录最近一次业务日志，用于风控发生时回溯「哪个模块的哪一步」。
     * 由 Log.write 统一调用；风控通道自身不参与记录，避免自我覆盖。
     */
    @JvmStatic
    fun noteActivity(channel: LogChannel, message: String) {
        if (channel == LogChannel.RISK_CONTROL) return
        if (channel == LogChannel.RECORD || channel == LogChannel.CAPTURE) return
        val text = message.trim()
        if (text.isEmpty()) return
        val moduleName = channel.moduleDomain.displayName
        lastModule = moduleName
        lastAction = if (text.length > 140) text.take(140) + "…" else text
        // 兜底：业务日志里直接出现「人气太旺」等限流提示时也补记一条风控日志。
        if (rateLimitKeywords.any { text.contains(it, ignoreCase = true) }) {
            reportRateLimitFromLog(moduleName, text)
        }
    }

    /** RPC 响应命中风控/验证：按内容判定类型后写入「风控日志」。 */
    @JvmStatic
    fun reportRisk(source: String?, code: String, message: String) {
        emit(
            kind = classify(code, message),
            module = moduleOf(source),
            function = functionOf(source),
            code = code,
            detail = message,
        )
    }

    /** 验证码 UI 环节命中（滑块/拼图）：source 为场景描述，detail 为识别细节。 */
    @JvmStatic
    fun reportCaptcha(source: String?, detail: String) {
        emit(
            kind = KIND_CAPTCHA,
            module = moduleOf(source),
            function = functionOf(source),
            code = "",
            detail = detail,
        )
    }

    /**
     * 兜底上报：日志正文直接命中限流关键词。
     * 文案里的「功能」用最近一步业务日志表达，并做节流避免重复刷屏。
     */
    private fun reportRateLimitFromLog(module: String, message: String) {
        val key = message.hashCode()
        val now = System.currentTimeMillis()
        if (key == fallbackKey && now - fallbackAtMs < FALLBACK_THROTTLE_MS) return
        fallbackKey = key
        fallbackAtMs = now
        emit(
            kind = KIND_RATE_LIMIT,
            module = module,
            function = "业务日志命中限流提示",
            code = "",
            detail = message,
        )
    }

    private fun classify(code: String, message: String): String {
        if (code.trim() == "1009" || rateLimitKeywords.any { message.contains(it, ignoreCase = true) }) {
            return KIND_RATE_LIMIT
        }
        if (captchaKeywords.any { message.contains(it, ignoreCase = true) }) {
            return KIND_CAPTCHA
        }
        return KIND_BLOCKED
    }

    /**
     * 模块名：优先用 RPC 来源（如 AntOrchard.grownRecords）反查日志目录里的模块归属，
     * 查不到时回落到「最近一次业务日志所属模块」。
     */
    private fun moduleOf(source: String?): String {
        val raw = source?.trim().orEmpty()
        if (raw.isNotEmpty()) {
            val head = raw.substringBefore('.').trim()
            val channel = LogCatalog.findBySourceTagAlias(raw) ?: LogCatalog.findBySourceTagAlias(head)
            if (channel != null) return channel.moduleDomain.displayName
        }
        return lastModule.ifBlank { "未知模块" }
    }

    /** 功能名：RPC 来源本身就是「类.方法」；没有来源时回落到最近一步日志。 */
    private fun functionOf(source: String?): String {
        val raw = source?.trim().orEmpty()
        if (raw.isNotEmpty()) return raw
        return lastAction.ifBlank { "未知功能" }
    }

    private fun emit(kind: String, module: String, function: String, code: String, detail: String) {
        try {
            val text = buildString {
                append("⛔ 风控命中｜类型=").append(kind)
                append("｜模块=").append(module)
                append("｜功能=").append(function)
                if (code.isNotBlank()) append("｜码=").append(code.trim())
                val reason = detail.trim()
                if (reason.isNotEmpty()) {
                    append("｜详情=").append(if (reason.length > 300) reason.take(300) + "…" else reason)
                }
            }
            Log.risk(text)
        } catch (t: Throwable) {
            // 风控日志本身绝不能影响主流程，静默忽略
        }
    }
}
