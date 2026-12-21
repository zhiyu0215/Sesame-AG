package io.github.aoguai.sesameag.util

import io.github.aoguai.sesameag.hook.ApplicationHookConstants
import io.github.aoguai.sesameag.model.BaseModel
import org.json.JSONObject

object RpcOfflineRisk {
    private const val TAG = "风控"
    private val directRiskCodes = setOf("1009")
    private val offlineModeCodes = setOf("I07")
    private const val XLIGHT_TRAFFIC_RESTRICTION_CODE = "217"
    private const val XLIGHT_TRAFFIC_RESTRICTION_SSP_CODE = "61002"

    private val verificationKeywords =
        listOf(
            "需要验证", "需要驗證", "進行驗證", "进行验证",
            "保障你的正常存取", "保障你的正常访问",
        )

    private val recoverableVerificationKeywords = verificationKeywords +
        listOf("滑块", "滑塊", "验证码", "驗證碼", "captcha")

    private val hardBlockKeywords =
        listOf("访问受限", "訪問受限", "访问被拒绝", "訪問被拒絕")

    private val riskKeywords = verificationKeywords + hardBlockKeywords + listOf("访问异常", "訪問異常")

    /**
     * 业务限流文案：服务端只是"当前拥挤"，稍后重试或换一条任务即可，不代表账号被风控。
     *
     * 刻意**不包含**「系统繁忙」——那更可能是真实故障，跳过会掩盖问题，
     * 因此仍按原有风控流程处理。
     */
    private val businessLimitKeywords =
        listOf("人数过多", "请稍后再试", "手速太快", "操作过于频繁")

    /** 风控判定结果分类。 */
    enum class RiskKind {
        /** 硬拦截：账号被风控/需要验证，必须暂停。 */
        HARD_BLOCK,

        /** 业务限流：单条任务受限，跳过即可继续。 */
        BUSINESS_LIMIT,

        /** 与风控无关。 */
        NONE,
    }

    /**
     * 纯函数分类器，不依赖任何状态，便于直接单测。
     *
     * 1009 存在二义性：`当前参与人数过多` 是业务限流，而 `访问被拒绝` 是硬拦截，
     * 因此必须先看文案、再回落到"看到 1009 就按历史行为处理"。
     */
    fun classify(
        code: String,
        message: String,
    ): RiskKind {
        val normalizedCode = code.trim()
        val normalizedMessage = message.trim()
        if (offlineModeCodes.contains(normalizedCode) || normalizedMessage.contains("离线模式")) {
            return RiskKind.NONE
        }
        // 硬拦截/验证类文案优先：真实风控响应里偶尔会附带"请稍后再试"这类话术，
        // 若先判业务限流就会被当成可跳过，等于把真风控放过。
        if (hardBlockKeywords.any { normalizedMessage.contains(it, ignoreCase = true) }) {
            return RiskKind.HARD_BLOCK
        }
        if (recoverableVerificationKeywords.any { normalizedMessage.contains(it, ignoreCase = true) }) {
            return RiskKind.HARD_BLOCK
        }
        if (businessLimitKeywords.any { normalizedMessage.contains(it, ignoreCase = true) }) {
            return RiskKind.BUSINESS_LIMIT
        }
        if (hasRiskKeyword(normalizedMessage)) {
            return RiskKind.HARD_BLOCK
        }
        // 1009 且无已知文案：保持历史行为，按硬拦截处理。
        if (directRiskCodes.contains(normalizedCode)) {
            return RiskKind.HARD_BLOCK
        }
        return RiskKind.NONE
    }


    /** 只用于本次真实响应；I07 的历史源错误不能归因到当前 RPC。 */
    fun isHardBlocked(jsonObject: JSONObject): Boolean {
        // 开关打开时，任何风控都只跳过当前这一条任务：这个函数被 20 多处"是否停止"的
        // 判断直接引用（并会触发 RpcDailyCircuit.markBlockedToday 把 RPC 标成今日停止），
        // 是整轮被中断的主阀门，必须在这里统一失效。
        if (isAutoSkipEnabled()) return false
        val code = extractCode(jsonObject).trim()
        val message = extractMessage(jsonObject)
        if (recoverableVerificationKeywords.any { message.contains(it, ignoreCase = true) }) return false
        if (code in offlineModeCodes || code == "2000" || message.contains("离线模式") || message.contains("登录超时")) return false
        if (jsonObject.optBoolean("success", false) || jsonObject.optBoolean("isSuccess", false)) return false
        // 业务限流（1009「当前参与人数过多」等）不是硬阻塞：既不能进离线，也不能把这个 RPC
        // 标记成"今日停止"，否则后续任务全部拿不到结果。开关关闭时保持原有行为。
        if (isBusinessLimit(code, message)) return false
        return code in directRiskCodes || hardBlockKeywords.any { message.contains(it) }
    }

    fun hasRiskKeyword(message: String): Boolean {
        if (message.isBlank()) {
            return false
        }
        return riskKeywords.any { keyword -> message.contains(keyword, ignoreCase = true) }
    }

    fun isOfflineRisk(
        code: String,
        message: String,
    ): Boolean {
        val normalizedCode = code.trim()
        val normalizedMessage = message.trim()
        if (offlineModeCodes.contains(normalizedCode) || normalizedMessage.contains("离线模式")) {
            return false
        }
        if (directRiskCodes.contains(normalizedCode)) {
            return true
        }
        return hasRiskKeyword(normalizedMessage)
    }

    fun isOfflineRisk(jsonObject: JSONObject): Boolean {
        val code = extractCode(jsonObject)
        val message = extractMessage(jsonObject)
        if (isOfflineRisk(code, message)) {
            return true
        }
        // RPC 触发全局离线后，任务层收到的是 I07 包装响应；真实风控码保存在源错误字段中。
        val sourceCode = jsonObject.optString("offlineSourceCode")
        val sourceMessage = jsonObject.optString("offlineSourceMessage")
        if (sourceCode.isNotBlank() && isOfflineRisk(sourceCode, sourceMessage)) {
            return true
        }
        val stopObject = jsonObject.optJSONObject("_taskFlowStopObject")
        return stopObject != null && isOfflineRisk(stopObject)
    }

    fun isAdTrafficRisk(jsonObject: JSONObject): Boolean =
        sequenceOf(jsonObject, jsonObject.optJSONObject("resData"))
            .filterNotNull()
            .any { response ->
                response.optString("retCode") == XLIGHT_TRAFFIC_RESTRICTION_CODE &&
                    response.optString("sspErrorCode") == XLIGHT_TRAFFIC_RESTRICTION_SSP_CODE
            }

    /**
     * 风控自动跳过开关（默认开）。
     *
     * 打开：命中任何风控都只跳过**当前这一条具体任务**并继续下一条，不进入全局离线。
     * 关闭：恢复上游行为——进入离线冷却并停掉整轮。
     */
    fun isAutoSkipEnabled(): Boolean =
        runCatching { BaseModel.businessLimitSkipEnabled.value }.getOrNull() ?: true

    /**
     * 业务限流（1009「当前参与人数过多」等）：属于业务受限，不是账号风控。
     *
     * 命中即按「跳过当前条目」处理；不会进离线，也不会把 RPC 标记成今日停止。
     */
    fun isBusinessLimit(
        code: String,
        message: String,
    ): Boolean = isAutoSkipEnabled() && classify(code, message) == RiskKind.BUSINESS_LIMIT

    /**
     * 真正的硬风控：会让调用方停下当前轮或进入离线。
     *
     * 自动跳过开关打开时恒为 false——调用方据此不再把风控当停止条件。
     */
    fun isHardOfflineRisk(
        code: String,
        message: String,
    ): Boolean = isOfflineRisk(code, message) && !isAutoSkipEnabled()

    fun isHardOfflineRisk(jsonObject: JSONObject): Boolean {
        if (!isOfflineRisk(jsonObject)) return false
        if (!isAutoSkipEnabled()) return true
        return false
    }

    fun enterOfflineIfNeeded(
        source: String,
        code: String,
        message: String,
    ): Boolean {
        if (!isOfflineRisk(code, message)) {
            return false
        }
        if (isAutoSkipEnabled()) {
            // 统一入口豁免：任何风控（业务限流 / 硬拦截 / 验证）都只跳过当前这一条，
            // 由任务层记一条风控中心日志后继续执行下一个具体任务。
            // 次数统计放在任务层（TaskFlow），那里一跳过就是一条任务，不会重复计数。
            val businessLimit = isBusinessLimit(code, message)
            RiskReport.report(
                result = RiskReport.Result.SKIP_TASK,
                rpc = source,
                code = code,
                message = message,
                note = if (businessLimit) {
                    "业务限流，跳过该任务继续下一条"
                } else {
                    "命中风控拦截，跳过该任务继续下一条"
                },
            )
            return false
        }
        if (!ApplicationHookConstants.isOffline()) {
            val detail = buildDetail(source, code, message)
            // 风控/验证(含滑块)命中时显式落错误日志，保留触发响应的原始线索，
            // 避免仅静默进入离线模式而在日志中查不到任何风控痕迹。
            Log.error(TAG, "命中风控/验证拦截，进入离线 | $detail")
            RiskReport.report(
                result = RiskReport.Result.PAUSED,
                rpc = source,
                code = code,
                message = message,
                note = "命中风控判定，进入离线冷却",
            )
            ApplicationHookConstants.enterOffline(
                ApplicationHookConstants.getOfflineCooldownMs(),
                "auth_like",
                detail,
            )
        }
        return true
    }

    fun enterOfflineIfNeeded(
        source: String,
        jsonObject: JSONObject,
    ): Boolean {
        val code = extractCode(jsonObject)
        val message = extractMessage(jsonObject)
        if (enterOfflineIfNeeded(source, code, message)) {
            return true
        }
        val stopObject = jsonObject.optJSONObject("_taskFlowStopObject") ?: return false
        return enterOfflineIfNeeded(source, stopObject)
    }

    fun extractCode(jsonObject: JSONObject): String =
        sequenceOf(
            jsonObject.opt("resultCode")?.toString(),
            jsonObject.opt("errorCode")?.toString(),
            jsonObject.opt("error")?.toString(),
            jsonObject.opt("errorTip")?.toString(),
            jsonObject.opt("code")?.toString(),
            jsonObject.opt("retCode")?.toString(),
            jsonObject.opt("sspErrorCode")?.toString(),
            jsonObject.opt("errCode")?.toString(),
        ).firstOrNull { !it.isNullOrBlank() }.orEmpty()

    fun extractMessage(jsonObject: JSONObject): String =
        sequenceOf(
            jsonObject.optString("resultDesc"),
            jsonObject.optString("resultView"),
            jsonObject.optString("memo"),
            jsonObject.optString("desc"),
            jsonObject.optString("errorMessage"),
            jsonObject.optString("errorMsg"),
            jsonObject.optString("sspErrorMsg"),
            jsonObject.optString("message"),
        ).filter { it.isNotBlank() }
            .joinToString(" | ")

    private fun buildDetail(
        source: String,
        code: String,
        message: String,
    ): String =
        buildString {
            append(source)
            if (code.isNotBlank()) {
                append(" code=")
                append(code)
            }
            if (message.isNotBlank()) {
                append(" msg=")
                append(message.take(300))
            }
        }
}
