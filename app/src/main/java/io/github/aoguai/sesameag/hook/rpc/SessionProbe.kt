package io.github.aoguai.sesameag.hook.rpc

import io.github.aoguai.sesameag.hook.ApplicationHook
import io.github.aoguai.sesameag.hook.ApplicationHookConstants
import io.github.aoguai.sesameag.hook.ApplicationHookUtils
import io.github.aoguai.sesameag.task.antMember.AntMemberRpcCall
import io.github.aoguai.sesameag.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 登录态探针。
 *
 * 定时到点时宿主进程可能刚被闹钟拉起，登录服务尚未完成初始化，此时本地检查
 * （离线标记、rpcBridge 非空、userId 非空）全部通过，但每一条真实 RPC 都会返回
 * 2000「登录超时」。手动打开支付宝能跑，正是因为宿主自己走完了启动流程。
 *
 * 本探针在每轮开跑前先发一条最轻的 RPC 探一次登录态，失败则按 0/5/10/15/20 秒
 * 递增重试（与 Sesame-GR 的 `reLoginCount * 5000` 一致，但**不拉起前台 Activity**）。
 */
object SessionProbe {

    private const val TAG = "SessionProbe"

    /** 单次探针超时（毫秒），对齐 GR 的 FutureTask 10 秒。 */
    private const val PROBE_TIMEOUT_MS = 10_000L

    /** 递增重试间隔（毫秒），对齐 GR 的 0/5/10/15/20 秒。 */
    private val RETRY_DELAYS_MS = longArrayOf(0L, 5_000L, 10_000L, 15_000L, 20_000L)

    /** 探针结论。 */
    enum class Result(val label: String) {
        /** 登录态可用，可以正常开跑。 */
        READY("正常"),

        /** 宿主返回了明确失败（2000 / 离线 fallback），登录态不可用。 */
        NOT_READY("未就绪"),

        /** 探针超时，无法确认。 */
        TIMEOUT("探针超时"),
    }

    /** 最近一次探针结论。 */
    @Volatile
    var lastResult: Result = Result.READY
        private set

    /** 最近一次探针时间戳（毫秒）。 */
    @Volatile
    var lastProbeAt: Long = 0L
        private set

    /**
     * 本轮是否已确认宿主登录态不可用。
     *
     * 由 [markHostSessionNotReady] 在真实 RPC 撞到 2000 时置位，供自动挂起阈值跳过
     * 这类「环境态失败」；探针成功或新一轮开始时由 [resetRound] 清除。
     */
    private val hostSessionNotReady = AtomicBoolean(false)

    /**
     * 探一次登录态，失败按 0/5/10/15/20 秒递增重试，最多 5 次。
     *
     * 全程不置离线、不停任务、不拉起前台。
     *
     * @param source 触发来源（写进日志，便于排查是定时还是手动）。
     */
    suspend fun awaitReady(source: String): Result {
        resetRound()
        clearStaleOffline(source)
        var recovered = false
        RETRY_DELAYS_MS.forEachIndexed { index, delayMs ->
            if (delayMs > 0L) delay(delayMs)
            val result = probeOnce()
            lastResult = result
            lastProbeAt = System.currentTimeMillis()
            if (result == Result.READY) {
                hostSessionNotReady.set(false)
                if (index > 0) {
                    Log.record(TAG, "✅ 登录态第 ${index + 1} 次探针就绪（来源=$source），放行本轮")
                }
                return Result.READY
            }
            // 单纯重发请求没有意义：桥里缓存的是宿主上一代会话对象，宿主换过实例后
            // 每条 RPC 都会稳定返回 2000。第一次失败就换桥，并请求宿主重登。
            if (!recovered) {
                recovered = true
                ApplicationHook.rebuildRpcBridge("session_probe:$source")
            }
            ApplicationHookUtils.reLoginByBroadcast()
            val more = if (index < RETRY_DELAYS_MS.lastIndex) {
                "，${RETRY_DELAYS_MS[index + 1] / 1000} 秒后重试"
            } else {
                "，重试已用尽"
            }
            Log.record(TAG, "⏳ 登录态探针第 ${index + 1}/${RETRY_DELAYS_MS.size} 次$result（来源=$source）$more")
        }
        hostSessionNotReady.set(true)
        return lastResult
    }

    /**
     * 清理上一轮遗留的离线状态。
     *
     * 离线标记一旦置位，`RequestManager.tryBlockByOffline()` 会直接拦掉所有 RPC，
     * 探针永远只能拿到「离线模式」兜底 JSON、永远判不了就绪，于是整轮反复延后、
     * 通知栏一直挂着暂停。定时轮开始前先把这个残留状态清掉，重新探一次真实结论。
     */
    private fun clearStaleOffline(source: String) {
        if (!ApplicationHookConstants.isOffline()) return
        val reason = ApplicationHookConstants.offlineReason
        Log.record(TAG, "🧹 清除上一轮遗留离线状态（reason=$reason），重新探测登录态（来源=$source）")
        ApplicationHookConstants.setOffline(false)
    }

    /**
     * 标记宿主登录态不可用（真实 RPC 撞到 2000 时由 RPC 桥调用）。
     *
     * 只影响「是否计入连续失败挂起」，不改变任务执行流程。
     */
    fun markHostSessionNotReady(code: String, message: String) {
        if (hostSessionNotReady.compareAndSet(false, true)) {
            Log.record(TAG, "⚠️ 标记宿主登录态不可用: code=$code, message=$message")
        }
    }

    /** 本轮是否已确认宿主登录态不可用（环境态失败，不应触发自动挂起）。 */
    fun isHostSessionNotReady(): Boolean = hostSessionNotReady.get()

    /** 新一轮开始时清除上一轮的标记。 */
    fun resetRound() {
        hostSessionNotReady.set(false)
    }

    /**
     * 单次探针。走与正常任务完全相同的 RPC 通道，因此 2000 会被 RPC 桥正常识别。
     */
    private suspend fun probeOnce(): Result =
        withTimeoutOrNull(PROBE_TIMEOUT_MS) {
            runInterruptible(Dispatchers.IO) {
                try {
                    classify(AntMemberRpcCall.queryPointCert(1, 20))
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    Log.printStackTrace(TAG, "登录态探针异常", e)
                    Result.NOT_READY
                }
            }
        } ?: Result.TIMEOUT

    /**
     * 判定探针响应是否代表登录态可用。
     *
     * 离线/风控拦截时 `RequestManager` 会返回 `RpcFallbackJsonFactory` 的兜底 JSON
     * （`success=false`、`resultCode=I07`），这类响应不能算就绪。
     */
    private fun classify(response: String?): Result {
        if (response.isNullOrBlank()) return Result.NOT_READY
        val text = response.trim()
        if (text.contains("登录超时") || text.contains("离线模式") || text.contains("账号会话")) {
            return Result.NOT_READY
        }
        return try {
            val json = JSONObject(text)
            if (!json.optBoolean("success", true)) return Result.NOT_READY
            val resultCode = json.optString("resultCode", "")
            if (resultCode == "I07") Result.NOT_READY else Result.READY
        } catch (e: Exception) {
            // 非 JSON 响应：能拿到内容说明通道是通的，按就绪处理。
            Log.record(TAG, "登录态探针响应不是 JSON，按就绪处理: ${text.take(80)}")
            Result.READY
        }
    }
}
