package io.github.aoguai.sesameag.util

import io.github.aoguai.sesameag.hook.ApplicationHookConstants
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

    /** 只用于本次真实响应；I07 的历史源错误不能归因到当前 RPC。 */
    fun isHardBlocked(jsonObject: JSONObject): Boolean {
        val code = extractCode(jsonObject).trim()
        val message = extractMessage(jsonObject)
        if (recoverableVerificationKeywords.any { message.contains(it, ignoreCase = true) }) return false
        if (code in offlineModeCodes || code == "2000" || message.contains("离线模式") || message.contains("登录超时")) return false
        if (jsonObject.optBoolean("success", false) || jsonObject.optBoolean("isSuccess", false)) return false
        return code in directRiskCodes || hardBlockKeywords.any { message.contains(it) }
    }

    fun hasRiskKeyword(message: String): Boolean {
        if (message.isBlank()) {
            return false
        }
        return riskKeywords.any { keyword -> message.contains(keyword, ignoreCase = true) }
    }

    /** 把命中的关键词归类成风控类型，供风控日志标注。 */
    fun classifyRisk(
        code: String,
        message: String,
    ): RiskKind {
        val text = message.trim()
        val normalizedCode = code.trim()
        if (text.contains("人气太旺") || text.contains("太旺")) {
            return RiskKind.AD_TRAFFIC
        }
        if (text.contains("滑块") || text.contains("滑塊") ||
            text.contains("拼图") || text.contains("拼圖") ||
            text.contains("验证码", ignoreCase = true) ||
            text.contains("驗證碼", ignoreCase = true) ||
            text.contains("captcha", ignoreCase = true)
        ) {
            return RiskKind.SLIDER_CAPTCHA
        }
        if (hardBlockKeywords.any { text.contains(it, ignoreCase = true) } || directRiskCodes.contains(normalizedCode)) {
            return RiskKind.ACCESS_DENIED
        }
        if (verificationKeywords.any { text.contains(it, ignoreCase = true) }) {
            return RiskKind.VERIFY_REQUIRED
        }
        return RiskKind.OTHER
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
        matchesAdTrafficCode(jsonObject, 0) ||
            jsonObject.optJSONObject("_taskFlowStopObject")?.let { matchesAdTrafficCode(it, 0) } == true

    /** 与 extractCode 保持一致的风控码字段集合。 */
    private val adTrafficCodeFields = arrayOf(
        "code", "resultCode", "errorCode", "retCode", "errCode", "error", "sspErrorCode",
    )

    /** 风控码可能出现的嵌套层级。 */
    private val adTrafficNestedKeys = arrayOf("resData", "result", "data", "extendInfo")

    /**
     * 递归匹配“人气太旺啦”风控码。
     *
     * 原实现只在同一对象上同时要求 `retCode == 217` 且 `sspErrorCode == 61002`，
     * 而真实响应里风控码常落在 `code` / `resultCode` / `errorCode` 上、并嵌在
     * `resData` 等子对象中，两个码也未必同时出现，导致该风控从未被识别。
     */
    private fun matchesAdTrafficCode(node: JSONObject?, depth: Int): Boolean {
        if (node == null || depth > 4) {
            return false
        }
        for (field in adTrafficCodeFields) {
            val value = node.optString(field).trim()
            if (value == XLIGHT_TRAFFIC_RESTRICTION_CODE || value == XLIGHT_TRAFFIC_RESTRICTION_SSP_CODE) {
                return true
            }
        }
        val message = extractMessage(node)
        if (message.contains("人气太旺") || message.contains("太旺")) {
            return true
        }
        for (key in adTrafficNestedKeys) {
            if (matchesAdTrafficCode(node.optJSONObject(key), depth + 1)) {
                return true
            }
        }
        return false
    }

    /**
     * “人气太旺啦”专用记录：该风控走 XLight 217/61002，不一定会命中通用关键词判定，
     * 因此各模块判定到它时必须显式调用本方法，保证风控日志不漏输出。
     */
    @JvmStatic
    @JvmOverloads
    fun recordAdTrafficRisk(
        source: String,
        response: JSONObject,
        handled: String = "业务限流，本轮暂停该项",
    ): Boolean {
        if (!isAdTrafficRisk(response)) {
            return false
        }
        RiskLog.record(
            kind = RiskKind.AD_TRAFFIC,
            source = source,
            handled = handled,
            detail = extractMessage(response),
        )
        return true
    }

    fun enterOfflineIfNeeded(
        source: String,
        code: String,
        message: String,
    ): Boolean {
        if (!isOfflineRisk(code, message)) {
            return false
        }
        val detail = buildDetail(source, code, message)
        val alreadyOffline = ApplicationHookConstants.isOffline()
        // 风控/验证(含滑块)命中时写入独立风控通道，保留触发响应的原始线索，
        // 避免仅静默进入离线模式而在日志中查不到任何风控痕迹。
        RiskLog.record(
            kind = classifyRisk(code, message),
            source = source,
            handled = if (alreadyOffline) "已处于离线暂停状态，重复命中" else "进入离线暂停，等待验证解除",
            detail = detail,
        )
        if (!alreadyOffline) {
            Log.error(TAG, "命中风控/验证拦截，进入离线 | $detail")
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
