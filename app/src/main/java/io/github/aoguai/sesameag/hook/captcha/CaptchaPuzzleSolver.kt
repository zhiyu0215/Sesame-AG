package io.github.aoguai.sesameag.hook.captcha

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.Window
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.RiskReport
import io.github.aoguai.sesameag.util.RandomUtil
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 自动处理「对准图片」的拼图滑块验证码（H5 WebView 渲染）。
 *
 * 流程：验证被要求时 [arm] → 主线程每秒扫描一次窗口找 WebView → PixelCopy 截图
 * → 工作线程识别滑块按钮/轨道终点并做图像匹配得到缺口位移 → 主线程用触摸事件把滑块拖过去。
 *
 * 约束（同时避免加重风控）：每个验证码窗口最多自动拖动 [DEFAULT_ATTEMPTS] 次，
 * 识别置信度不够就不动手，只在验证被要求后的窗口期内扫描。
 * 拼图方案失败（没有 H5 拼图窗口 / 自动尝试次数用完）时执行调用方传入的兜底逻辑。
 *
 * 坐标常量按 GR 记录的设备布局（参考宽度 1264）缩放，其它布局可能识别不到滑块——
 * 这时只记日志并保存截图，不会拖动。
 */
internal object CaptchaPuzzleSolver {
    private const val TAG = "CaptchaPuzzleSolver"
    private val MAIN = Handler(Looper.getMainLooper())

    private const val POLL_MS = 1000L
    private const val MAX_POLLS = 60

    /**
     * 被动扫描的窗口期（秒）。页面打开后用户往往过几秒甚至一两分钟才点入口，验证码才弹出来；
     * 页面重新回到前台时会重新计时，所以这里只决定“停在页面上不动时最多等多久”。
     */
    private const val PASSIVE_POLLS = 300

    /** 同一个窗口最多截图分析多少次。 */
    private const val MAX_CAPTURES_PER_WINDOW = 200

    /** 被动扫描时连续多少次找不到 WebView 就安静退出。 */
    private const val PASSIVE_NO_WEBVIEW_POLLS = 5
    private const val DEFAULT_ATTEMPTS = 4
    private const val RETRY_POLLS = 30
    private const val MATCH_BUDGET_MS = 3500L
    private const val SLIDE_MIN_MS = 850L
    private const val SLIDE_MAX_MS = 950L

    /** 连续扫描多少次都没有找到 WebView 就判定"不是 H5 拼图"，立即退回本地滑动方案。 */
    private const val NO_WEBVIEW_POLLS = 2

    private const val REFERENCE_WIDTH = 1264f
    private const val START_X = 236f

    /** 按钮中心相对截图高度的比例（实测 711/1039≈0.684）。 */
    private const val VERTICAL_RATIO = 0.684f

    // 同一验证码在不同设备有不同的水平留白：固定坐标只作宽松候选提示，真正的按钮靠颜色连通块识别
    private const val START_TOLERANCE = 130f
    private const val VERTICAL_TOLERANCE = 700f

    /**
     * 每个验证码 WebView 已经自动拖动的次数；按 WebView 计数，验证成功或进程重建都会归零。
     * 仅主线程访问。
     */
    private val attempts = WeakHashMap<View, Int>()
    private val captures = WeakHashMap<View, Int>()

    /** 同一窗口的 no-track 截图存档节流，避免被动扫描期间把普通页面反复写进 puzzle.zip。 */
    private val noTrackSaved = WeakHashMap<View, Long>()
    private val lastDiag = WeakHashMap<View, String>()

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SesamePuzzleSolver").apply { isDaemon = true }
    }

    // 以下仅主线程访问
    private var polling = false
    private var busy = false
    private var polls = 0
    private var maxPolls = MAX_POLLS

    /** 连续多少次扫描没有发现 WebView，用于尽快退回本地滑动方案。 */
    private var noWebPolls = 0

    /** 扫描循环的令牌：每次（重新）开始换新值，旧循环下一次触发时发现令牌不符就自己退出。 */
    private var pollToken = 0
    private var hintDialog = WeakReference<Dialog>(null)

    /** 被动扫描时不刷验证记录，直到真的识别到拼图滑块。 */
    @Volatile
    private var quiet = false

    private var disabledLogged = false

    /** 拼图方案失败时执行的兜底逻辑，只会执行一次。 */
    private var fallback: (() -> Unit)? = null
    private var fallbackFired = false

    /** 拼图方案是否正在接管验证（供页面处理器判断是否要先让路）。 */
    @Volatile
    private var handling = false

    /** 本轮是否真的识别到并拖动过拼图。 */
    @Volatile
    private var sawPuzzle = false

    fun sawPuzzle(): Boolean = sawPuzzle

    fun arm(source: String): Boolean = arm(source, null, null, MAX_POLLS)

    fun arm(source: String, dialog: Dialog?): Boolean = arm(source, dialog, null, MAX_POLLS)

    /**
     * @param onFallback 拼图方案失败（没有 H5 拼图窗口，或自动尝试次数用完）时执行；null 表示不兜底
     * @param polls 监视窗口期（秒）；弹窗场景可传小一点，尽早退回原有逻辑
     * @return true 表示已开始监视（拼图方案接管），false 表示开关关闭
     */
    fun arm(source: String, dialog: Dialog?, onFallback: (() -> Unit)?, polls: Int = MAX_POLLS): Boolean {
        if (!CaptchaSettings.autoSlideEnabled) {
            if (!disabledLogged) {
                disabledLogged = true
                Log.i(TAG, "自动图片滑块开关已关闭，不处理（来源[$source]）")
            }
            return false
        }
        handling = true
        val window = max(3, polls)
        MAIN.post {
            if (dialog != null) hintDialog = WeakReference(dialog)
            quiet = false
            maxPolls = window
            this.polls = 0
            noWebPolls = 0
            fallback = onFallback
            fallbackFired = false
            sawPuzzle = false
            if (polling) return@post
            cleanupNoSlider() // 上次残留的没拖动过的截图
            Log.i(TAG, "开始监视验证窗口，最长 $window 秒（来源[$source]）")
            startPolling()
        }
        return true
    }

    /** 拼图方案是否正在接管验证。 */
    fun isHandling(): Boolean = handling

    /** 指定视图中是否包含（支付宝的）WebView。 */
    fun containsWebView(root: View?): Boolean = findWebView(root) != null

    /**
     * 被动触发（页面恢复）：静默扫描，平时不写验证记录，识别到拼图滑块才转为正常流程。
     * 已经在静默扫描时只把窗口期重新计时，真正接管验证期间不打断也不延长。
     */
    fun armPassive(source: String, onFallback: (() -> Unit)? = null) {
        MAIN.post {
            if (!CaptchaSettings.autoSlideEnabled) return@post
            if (polling) {
                // 用户常常先打开页面逛一会儿再点入口，中途还可能返回首页再进来：
                // 已经在自己扫描时不要把窗口期卡在第一次打开页面的时间点。
                if (quiet) {
                    polls = 0
                    maxPolls = PASSIVE_POLLS
                }
                return@post
            }
            quiet = true
            maxPolls = PASSIVE_POLLS
            polls = 0
            noWebPolls = 0
            fallback = onFallback
            fallbackFired = false
            sawPuzzle = false
            Log.i(TAG, "被动扫描开始($source)，最长 $PASSIVE_POLLS 秒")
            startPolling()
        }
    }

    /** 开始一条新的扫描循环（主线程）：令牌加一，之前排着队的旧循环不再执行。 */
    private fun startPolling() {
        polling = true
        pollToken++
        schedulePoll(pollToken)
    }

    private fun schedulePoll(token: Int) {
        MAIN.postDelayed({ poll(token) }, POLL_MS)
    }

    private fun poll(token: Int) {
        // 拖动完成/窗口期结束/重新开始后，旧循环排着队的这一次不能再跑。
        if (token != pollToken || !polling) return
        try {
            polls++
            var webFound = false
            if (!busy) webFound = scanOnce()
            if (webFound) {
                noWebPolls = 0
            } else if (!busy) {
                noWebPolls++
            }
            // 被动扫描时页面已经没有 WebView：安静退出，不必扫满整个窗口期。
            if (quiet && noWebPolls >= PASSIVE_NO_WEBVIEW_POLLS) {
                polling = false
                Log.i(TAG, "被动扫描结束($polls 秒)，页面已无 WebView")
                return
            }
            // 连续几次都没有 WebView：当前弹窗/页面不是 H5 拼图，立刻退回原有滑动逻辑。
            if (noWebPolls >= NO_WEBVIEW_POLLS && !quiet && fallback != null) {
                polling = false
                fireFallback("未发现H5拼图窗口")
                return
            }
            if (polls >= maxPolls) {
                polling = false
                if (quiet) {
                    Log.i(TAG, "被动扫描结束($polls 秒)，未发现拼图")
                } else {
                    Log.i(TAG, "监视窗口期结束，没有可处理的拼图窗口")
                }
                if (!quiet) {
                    // 最后一次扫描刚发起截图时分析还在进行，稍后才会存图：等它做完再清理。
                    if (busy) {
                        MAIN.postDelayed({ cleanupNoSlider() }, 6000L)
                    } else {
                        cleanupNoSlider()
                    }
                    fireFallback("监视窗口期结束未识别到拼图")
                }
                return
            }
            schedulePoll(token)
        } catch (t: Throwable) {
            polling = false
            Log.printStackTrace(TAG, t)
        }
    }

    /** 拼图方案失败时执行一次兜底逻辑（项目原有的滑动到底方案）。 */
    private fun fireFallback(reason: String) {
        handling = false
        val action = fallback
        fallback = null
        if (action == null || fallbackFired) return
        fallbackFired = true
        Log.i(TAG, "拼图方案未完成($reason)，执行兜底逻辑")
        RiskReport.report(
            result = RiskReport.Result.VERIFY_FAILED,
            rpc = "PuzzleCaptcha",
            message = reason,
            note = "拼图方案未完成，已退回原有滑动兜底",
        )
        try {
            action.invoke()
        } catch (t: Throwable) {
            Log.printStackTrace("$TAG#兜底滑动失败", t)
        }
    }

    private class Target(val root: View, val window: Window?)

    /** 当前可见窗口：栈顶 Activity + 被监控到的显示中对话框（对话框靠后，优先扫描）。 */
    private fun windows(): List<Target> {
        val targets = ArrayList<Target>()
        val top: Activity? = CaptchaWindows.topActivity()
        if (top != null && !top.isFinishing && top.window != null) {
            targets.add(Target(top.window.decorView, top.window))
        }
        for (ref in CaptchaWindows.dialogs()) {
            val dialog = ref.get() ?: continue
            // Window 是 Java getter，先取局部量才能对 decorView 做智能转换。
            val window = dialog.window
            if (dialog.isShowing && window != null) {
                targets.add(Target(window.decorView, window))
            }
        }
        val hinted = hintDialog.get()
        // window 同样是 Java getter，取出来判空后再用。
        val hintedWindow = if (hinted != null && hinted.isShowing) hinted.window else null
        if (hintedWindow != null) {
            val decor = hintedWindow.decorView
            if (targets.none { it.root === decor }) targets.add(Target(decor, hintedWindow))
        }
        return targets
    }

    /** @return 本次扫描是否找到了 WebView（找到但暂不截图也算，用于判断当前页面是不是 H5） */
    private fun scanOnce(): Boolean {
        val targets = windows()
        for (i in targets.indices.reversed()) {
            val target = targets[i]
            val root = target.root
            if (!root.isShown) continue
            val web = findWebView(root) ?: continue
            if (!web.isShown || web.width < 400 || web.height < 400 || attemptsOf(web) >= maxAttempts()) {
                return true
            }
            val count = captures[root] ?: 0
            if (count >= MAX_CAPTURES_PER_WINDOW) return true
            captures[root] = count + 1
            busy = true
            capture(target, web) { bitmap, error ->
                if (bitmap == null) {
                    diag(root, "截图失败:$error")
                    busy = false
                } else {
                    submit(target, web, bitmap)
                }
            }
            return true
        }
        return false
    }

    private fun findWebView(view: View?): View? {
        if (view == null) return null
        var nested: View? = null
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val candidate = findWebView(view.getChildAt(i))
                if (candidate != null) nested = candidate
            }
        }
        if (nested != null) return nested
        return if (isWebView(view)) view else null
    }

    /** 支付宝的验证码在 com.alipay.mywebview.sdk.WebView 里渲染，它不一定继承 android.webkit.WebView。 */
    private fun isWebView(view: View): Boolean {
        if (view is android.webkit.WebView) return true
        val name = view.javaClass.name
        if (name == "android.webkit.WebView" || name == "com.alipay.mywebview.sdk.WebView") return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        val accessibility = view.accessibilityClassName ?: return false
        return "android.webkit.WebView".contentEquals(accessibility) ||
            "com.alipay.mywebview.sdk.WebView".contentEquals(accessibility)
    }

    /** 主线程：对 WebView 实际渲染画面截图（WebView 走硬件渲染，软件 draw 可能是空白）。 */
    private fun capture(target: Target, web: View, callback: (Bitmap?, String?) -> Unit) {
        if (web.width <= 0 || web.height <= 0) {
            callback(null, "invalid size")
            return
        }
        val bitmap = try {
            Bitmap.createBitmap(web.width, web.height, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            callback(null, "bitmap allocation failed: $t")
            return
        }
        val window = target.window
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && window != null) {
            val inWindow = IntArray(2)
            web.getLocationInWindow(inWindow)
            val source = Rect(inWindow[0], inWindow[1], inWindow[0] + web.width, inWindow[1] + web.height)
            try {
                PixelCopy.request(window, source, bitmap, { result ->
                    if (result == PixelCopy.SUCCESS) {
                        callback(bitmap, null)
                    } else {
                        bitmap.recycle()
                        callback(null, "PixelCopy result=$result")
                    }
                }, MAIN)
                return
            } catch (t: Throwable) {
                bitmap.recycle()
                callback(null, "PixelCopy failed: $t")
                return
            }
        }
        try {
            web.draw(Canvas(bitmap))
            callback(bitmap, null)
        } catch (t: Throwable) {
            bitmap.recycle()
            callback(null, "draw failed: $t")
        }
    }

    /** 主线程：把截图交给工作线程做识别与匹配。 */
    private fun submit(target: Target, web: View, bitmap: Bitmap) {
        val location = IntArray(2)
        web.getLocationOnScreen(location)
        val scale = web.width / REFERENCE_WIDTH
        try {
            worker.execute {
                val release = Runnable { busy = false }
                try {
                    analyze(target, web, bitmap, location, scale, release)
                } catch (t: Throwable) {
                    Log.printStackTrace(TAG, t)
                    if (!bitmap.isRecycled) bitmap.recycle()
                    MAIN.post(release)
                }
            }
        } catch (t: Throwable) {
            bitmap.recycle()
            busy = false
            Log.printStackTrace(TAG, t)
        }
    }

    /** 工作线程：识别滑块 → 图像匹配 → 结果回主线程执行拖动。 */
    private fun analyze(
        target: Target,
        web: View,
        bitmap: Bitmap,
        location: IntArray,
        scale: Float,
        release: Runnable,
    ) {
        val root = target.root
        val slider = detectSlider(bitmap, scale)
        if (slider != null && quiet && slider.hasTrackEnd()) {
            quiet = false // 按钮和轨道都识别到才像验证码；只有按钮多半是普通页面上的蓝/红按钮
            handling = true // 拼图方案接管，页面处理器不要再执行“滑动到底”
            Log.i(TAG, "被动扫描发现拼图滑块（未经接口/弹窗触发）：${slider.describe()}")
        }
        if (slider == null) {
            diag(root, "未识别到拼图滑块按钮（图片可能还在加载，或布局与参考设备不同）")
            // 没识别到滑块的图先都存着，验证结束后 cleanupNoSlider() 统一删掉。
            if (!quiet) saveSample(bitmap, "no-slider")
            bitmap.recycle()
            MAIN.post(release)
            return
        }
        if (!slider.atStart(scale)) {
            diag(root, "滑块不在轨道左端，跳过：${slider.describe()}")
            bitmap.recycle()
            MAIN.post(release)
            return
        }
        if (!slider.hasTrackEnd()) {
            diag(root, "未识别到轨道终点：${slider.describe()}")
            saveNoTrackThrottled(root, bitmap)
            bitmap.recycle()
            MAIN.post(release)
            return
        }
        val startX = location[0] + slider.centerX
        val startY = location[1] + slider.centerY
        val trackEndX = location[0] + slider.trackEndX
        val sourceLeft = (slider.centerX - slider.buttonWidth / 2f).roundToInt()
        val algorithm = CaptchaSliderMatcher.estimate(bitmap, startY, location[1], MATCH_BUDGET_MS, sourceLeft)
        // 第三种：算法；再叠加第一条（历史成功位置）与第二条（同图完整图差异），差异优先。
        val choice = CaptchaHistory.choose(bitmap, sourceLeft, startY, location[1], algorithm)
        val match = choice.result
        if (match == null || !match.success) {
            diag(root, "缺口位移识别失败（不拖动）：${match?.error ?: "无结果"}")
            saveSample(bitmap, "match-failed")
            bitmap.recycle()
            MAIN.post(release)
            return
        }
        // 先把拖动排到主线程，再做整屏截图存档：PNG 压缩一张 1080x2400 的图要 1~2 秒，
        // 放在拖动前会把验证页等没。
        MAIN.post { swipe(target, web, slider, match, startX, startY, trackEndX, choice.pending, release) }
        try {
            val sampleName = saveSample(bitmap, "matched-d${match.displacement}")
            // 成功时要把“补齐缺口的完整图”落盘，PNG 压缩同样放到拖动之后的工作线程做。
            CaptchaHistory.prepare(bitmap, choice.pending)
            Log.i(
                TAG,
                "拖动前截图已保存: $sampleName（位移=${match.displacement} 方法=${match.method} " +
                    "匹配耗时=${match.elapsedMs}ms）",
            )
        } finally {
            bitmap.recycle()
        }
    }

    /** 主线程：窗口仍然有效才拖动，并只拖一次。 */
    private fun swipe(
        target: Target,
        web: View,
        slider: Slider,
        match: CaptchaSliderMatcherCore.Result,
        startX: Float,
        startY: Float,
        trackEndX: Float,
        pending: CaptchaHistory.Pending?,
        release: Runnable,
    ) {
        val root = target.root
        if (!handling || fallbackFired || !web.isShown || !web.isAttachedToWindow ||
            attemptsOf(web) >= maxAttempts()
        ) {
            Log.i(
                TAG,
                "已算出位移(${match.displacement}px)，但放弃拖动：handling=$handling fallback=$fallbackFired " +
                    "shown=${web.isShown} attached=${web.isAttachedToWindow} attempts=${attemptsOf(web)}/${maxAttempts()} " +
                    "匹配方法=${match.method} 匹配耗时=${match.elapsedMs}ms",
            )
            release.run()
            return
        }
        val mapping = CaptchaSliderGeometry.map(match.displacement, startX, trackEndX)
        if (!mapping.success || mapping.touchDistance <= 0f) {
            diag(root, "轨道换算失败：${mapping.error}")
            release.run()
            return
        }
        val attempt = attemptsOf(web) + 1
        attempts[web] = attempt
        val duration = SLIDE_MIN_MS + RandomUtil.nextInt(0, (SLIDE_MAX_MS - SLIDE_MIN_MS + 1).toInt())
        Log.i(
            TAG,
            String.format(
                Locale.ROOT,
                "第%d/%d次识别成功，开始拖动：缺口位移=%dpx 触摸距离=%.0fpx 终点=%.0f 时长=%dms 轨道截断=%s " +
                    "方法=%s 分数=%.3f 耗时=%dms 滑块=%s 截图=%s",
                attempt, maxAttempts(), match.displacement, mapping.touchDistance, mapping.endX, duration,
                mapping.clamped, match.method, match.bestScore, match.elapsedMs, slider.describe(), "异步保存",
            ),
        )
        sawPuzzle = true
        CaptchaSwipe.start(web, startX, startY, mapping.endX, startY, duration, 4f) { sent, reason ->
            // 按下就被视图拒绝：手指相当于没碰到控件，这次不该占用尝试次数
            val downRejected = !sent && CaptchaSwipe.REASON_DOWN_REJECTED == reason
            if (downRejected) {
                attempts[web] = attempt - 1
                Log.i(TAG, "按下未生效（页面没有接收触摸的控件），本次不计入尝试，稍后重试")
            } else {
                Log.i(TAG, "拖动" + (if (sent) "已完成" else "未完成") + "（$reason）")
            }
            polling = false // 拖完先停止扫描，稍后按页面结果决定是结束还是重试
            if (sent) {
                // 抬起后 260ms 补一张“落点”截图：页面通常 1 秒左右才刷新。
                MAIN.postDelayed({
                    saveShot(target, web, "matched-land-d${match.displacement}-a$attempt")
                }, 260L)
            }
            // 验证成功会先显示“验证通过”几秒、窗口随后才关闭，固定 1.5 秒只判一次会把成功误判成失败。
            awaitWindowClosed(web, if (downRejected) 800L else 6000L, onClosed = {
                handling = false
                attempts.remove(web) // 验证成功：尝试次数归零
                Log.record("拼图验证✅成功（拖动后验证窗口已关闭）")
                RiskReport.report(
                    result = RiskReport.Result.AUTO_VERIFIED,
                    rpc = "PuzzleCaptcha",
                    note = "拖动后验证窗口已关闭",
                )
                commitHistory(pending) // 记录成功位移，并保存补齐缺口的完整图
                cleanupNoSlider() // 验证结束：只留包含验证码的截图
            }, onTimeout = {
                if (downRejected) {
                    retry(root)
                } else if (attempt < maxAttempts()) {
                    Log.i(TAG, "6 秒内验证窗口仍未关闭，第 $attempt 次没通过，等页面刷新出新图后重试")
                    saveAfterShot(target, web, match.displacement, attempt)
                    retry(root)
                } else {
                    Log.i(TAG, "6 秒内验证窗口仍未关闭，已自动尝试 $attempt 次，交给兜底逻辑")
                    saveAfterShot(target, web, match.displacement, attempt)
                    cleanupNoSlider()
                    // 诊断：记录用户随后手动完成的那一次触摸特征，用来和自动轨迹对比。
                    CaptchaSwipe.captureAfterFailure(web)
                    fireFallback("自动尝试 $attempt 次仍未通过")
                }
            })
            release.run()
        }
    }

    /**
     * 轮询等待验证窗口关闭：成功态会先显示“验证通过”，窗口过几秒才消失，所以不能只判一次。
     */
    private fun awaitWindowClosed(web: View, budgetMs: Long, onClosed: () -> Unit, onTimeout: () -> Unit) {
        val start = SystemClock.uptimeMillis()
        val step = object : Runnable {
            override fun run() {
                if (!web.isAttachedToWindow || !web.isShown) {
                    onClosed()
                    return
                }
                if (SystemClock.uptimeMillis() - start >= budgetMs) {
                    onTimeout()
                    return
                }
                MAIN.postDelayed(this, 300L)
            }
        }
        MAIN.postDelayed(step, 300L)
    }

    /** 每个窗口最多自动尝试几次（连续失败太多会加重风控，所以有上限）。 */
    private fun maxAttempts(): Int = DEFAULT_ATTEMPTS

    /** 拖完窗口还在时再截一张“拖动之后”的图，对照拖动前那张能看出滑块到底停在哪。 */
    private fun saveAfterShot(target: Target, web: View, displacement: Int, attempt: Int) {
        saveShot(target, web, "matched-after-d$displacement-a$attempt")
    }

    /** 验证成功后在工作线程记录位移/保存完整图，避免主线程做文件与压缩。 */
    private fun commitHistory(pending: CaptchaHistory.Pending?) {
        if (pending == null) return
        try {
            worker.execute { CaptchaHistory.commit(pending) }
        } catch (t: Throwable) {
            Log.printStackTrace(TAG, t)
        }
    }

    /** 截图并按名字存进 puzzle.zip（matched 前缀的会保留）。 */
    private fun saveShot(target: Target, web: View, name: String) {
        try {
            capture(target, web) { bitmap, _ ->
                if (bitmap == null) return@capture
                try {
                    worker.execute {
                        try {
                            saveSample(bitmap, name)
                        } finally {
                            bitmap.recycle()
                        }
                    }
                } catch (_: Throwable) {
                    bitmap.recycle()
                }
            }
        } catch (t: Throwable) {
            Log.printStackTrace(TAG, t)
        }
    }

    private fun attemptsOf(web: View): Int = attempts[web] ?: 0

    /**
     * 拖错后页面会刷新出新图：清掉这个窗口的截图计数和诊断去重，重新开始一轮监视（最多 [RETRY_POLLS] 秒）。
     */
    private fun retry(root: View) {
        if (!handling || fallbackFired) return // 已经兜底交给本地滑动，拼图方案不再抢回来
        captures.remove(root)
        lastDiag.remove(root)
        quiet = false
        maxPolls = RETRY_POLLS
        polls = 0
        startPolling() // 总是换新令牌：拖动完成时 polling 已置 false，旧循环会在下一次触发时自己退出
    }

    /** 同一窗口同一原因只记一次，避免每秒刷屏。 */
    private fun diag(root: View, message: String) {
        if (quiet) return
        if (message == lastDiag[root]) return
        lastDiag[root] = message
        Log.i(TAG, message)
    }

    /** 同一窗口 10 秒内只存一张 no-track，避免普通页面被误判后反复写盘。 */
    private fun saveNoTrackThrottled(root: View, bitmap: Bitmap) {
        val now = SystemClock.uptimeMillis()
        val last = noTrackSaved[root]
        if (last != null && now - last < 10_000L) return
        noTrackSaved[root] = now
        saveSample(bitmap, "no-track")
    }

    /**
     * 保存截图到 `puzzle.zip`（最多保留 20 张，超出丢最旧的）：条目名以 matched 开头的保留，
     * 其余在验证结束时删掉。返回条目名（保存失败返回 "未保存"）。
     */
    private fun saveSample(bitmap: Bitmap, tag: String): String {
        val name = CaptchaSampleArchive.save(bitmap, tag)
        return if (name == null) "未保存" else "puzzle.zip/$name"
    }

    /**
     * 验证结束（拖动完成/监视窗口期结束）后：只留拖动过的 matched 截图。
     * 开始新一轮监视前也会调用一次，清上次的残留。
     */
    private fun cleanupNoSlider() {
        try {
            worker.execute {
                try {
                    val deleted = CaptchaSampleArchive.deleteNonMatched()
                    if (deleted > 0) {
                        Log.i(TAG, "已清理 $deleted 张没有拖动过的截图，puzzle.zip 保留 matched 和成功完整图")
                    }
                } catch (t: Throwable) {
                    Log.printStackTrace(TAG, t)
                }
            }
        } catch (t: Throwable) {
            Log.printStackTrace(TAG, t)
        }
    }

    // ------------------------------------------------------------------ 滑块按钮与轨道识别

    private class Slider(
        val centerX: Float,
        val centerY: Float,
        val trackEndX: Float,
        val buttonWidth: Int,
    ) {
        fun hasTrackEnd(): Boolean =
            !trackEndX.isNaN() && !trackEndX.isInfinite() && trackEndX > centerX

        fun atStart(scale: Float): Boolean = abs(centerX - START_X * scale) <= START_TOLERANCE * scale

        fun describe(): String =
            "center=(${centerX.roundToInt()},${centerY.roundToInt()}) buttonWidth=$buttonWidth trackEnd=" +
                (if (hasTrackEnd()) trackEndX.roundToInt().toString() else "无")
    }

    private fun detectSlider(bitmap: Bitmap, scale: Float): Slider? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        return try {
            val expectedY = bitmap.height * VERTICAL_RATIO
            val scanTop = max(0, (expectedY - VERTICAL_TOLERANCE * scale).roundToInt())
            val scanBottom = min(bitmap.height, (expectedY + VERTICAL_TOLERANCE * scale).roundToInt())
            val scanLeft = max(0, ((START_X - 180f) * scale).roundToInt())
            val scanRight = min(bitmap.width, ((START_X + 220f) * scale).roundToInt())
            val component = findButtonComponent(bitmap, scanLeft, scanTop, scanRight, scanBottom, scale, expectedY)
                ?: return null
            val trackEnd = detectTrackEnd(bitmap, component[0], component[1], component[2], component[3], scale)
            Slider(
                (component[0] + component[2]) / 2f,
                (component[1] + component[3]) / 2f,
                trackEnd,
                component[2] - component[0] + 1,
            )
        } catch (t: Throwable) {
            Log.printStackTrace(TAG, t)
            null
        }
    }

    /**
     * 取一个连通的彩色块（蓝/红按钮）而不是所有蓝/红像素的包围盒：错误页常带另一块彩色插图，
     * 合并会让坐标漂移。返回 `[left, top, right, bottom]`，找不到返回 null。
     */
    private fun findButtonComponent(
        bitmap: Bitmap,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        scale: Float,
        expectedY: Float,
    ): IntArray? {
        val width = right - left
        val height = bottom - top
        if (width <= 0 || height <= 0) return null
        val visited = BooleanArray(width * height)
        val queue = IntArray(width * height)
        val minWidth = max(50, (60f * scale).roundToInt())
        val maxWidth = max(minWidth, (180f * scale).roundToInt())
        val minHeight = max(45, (55f * scale).roundToInt())
        val maxHeight = max(minHeight, (180f * scale).roundToInt())
        val minPixels = max(400, (1800f * scale * scale).roundToInt())
        val expectedX = START_X * scale
        var best: IntArray? = null
        var bestDistance = Float.MAX_VALUE
        for (index in visited.indices) {
            if (visited[index]) continue
            val x = left + index % width
            val y = top + index / width
            if (!isButtonColor(bitmap.getPixel(x, y))) {
                visited[index] = true
                continue
            }
            var head = 0
            var tail = 0
            queue[tail++] = index
            visited[index] = true
            var minX = x
            var maxX = x
            var minY = y
            var maxY = y
            while (head < tail) {
                val point = queue[head++]
                val px = point % width
                val py = point / width
                minX = min(minX, left + px)
                maxX = max(maxX, left + px)
                minY = min(minY, top + py)
                maxY = max(maxY, top + py)
                if (px > 0 && !visited[point - 1] && isButtonColor(bitmap.getPixel(left + px - 1, top + py))) {
                    visited[point - 1] = true
                    queue[tail++] = point - 1
                }
                if (px + 1 < width && !visited[point + 1] && isButtonColor(bitmap.getPixel(left + px + 1, top + py))) {
                    visited[point + 1] = true
                    queue[tail++] = point + 1
                }
                if (py > 0 && !visited[point - width] && isButtonColor(bitmap.getPixel(left + px, top + py - 1))) {
                    visited[point - width] = true
                    queue[tail++] = point - width
                }
                if (py + 1 < height && !visited[point + width] && isButtonColor(bitmap.getPixel(left + px, top + py + 1))) {
                    visited[point + width] = true
                    queue[tail++] = point + width
                }
            }
            val componentWidth = maxX - minX + 1
            val componentHeight = maxY - minY + 1
            val centerX = (minX + maxX) / 2f
            val centerY = (minY + maxY) / 2f
            if (tail < minPixels || componentWidth < minWidth || componentWidth > maxWidth ||
                componentHeight < minHeight || componentHeight > maxHeight ||
                abs(centerX - expectedX) > START_TOLERANCE * scale ||
                abs(centerY - expectedY) > VERTICAL_TOLERANCE * scale
            ) {
                continue
            }
            val distance = abs(centerX - expectedX) + abs(centerY - expectedY) * 0.5f
            if (best == null || distance < bestDistance) {
                best = intArrayOf(minX, minY, maxX, maxY)
                bestDistance = distance
            }
        }
        return best
    }

    private fun isButtonColor(color: Int): Boolean {
        val red = (color ushr 16) and 0xff
        val green = (color ushr 8) and 0xff
        val blue = color and 0xff
        return (blue >= 170 && green >= 60 && red <= 120 && blue - red >= 70) ||
            (red >= 160 && green <= 140 && blue <= 140 && red - blue >= 70)
    }

    /** 轨道是紧挨按钮右侧的浅色低饱和矩形，右端减去半个按钮宽度就是按钮中心能到的终点。 */
    private fun detectTrackEnd(
        bitmap: Bitmap,
        buttonLeft: Int,
        buttonTop: Int,
        buttonRight: Int,
        buttonBottom: Int,
        scale: Float,
    ): Float {
        val inferredWidth = buttonRight - buttonLeft + 1 + 2 * max(2, (3f * scale).roundToInt())
        val minRail = max(inferredWidth * 2, (300f * scale).roundToInt())
        var bestEnd = -1
        val inset = max(4, (16f * scale).roundToInt())
        var y = buttonTop + inset
        val yStep = max(2, (4f * scale).roundToInt())
        while (y <= buttonBottom - inset) {
            var x = buttonRight + 1
            val searchLimit = min(bitmap.width - 1, x + max(12, (12f * scale).roundToInt()))
            while (x <= searchLimit && !isLightNeutral(bitmap.getPixel(x, y))) x++
            val runStart = x
            while (x < bitmap.width && isLightNeutral(bitmap.getPixel(x, y))) x++
            val runEnd = x - 1
            if (runEnd - runStart + 1 >= minRail) bestEnd = max(bestEnd, runEnd)
            y += yStep
        }
        return if (bestEnd < 0) Float.NaN else bestEnd + 1f - inferredWidth / 2f
    }

    private fun isLightNeutral(color: Int): Boolean {
        val red = (color ushr 16) and 0xff
        val green = (color ushr 8) and 0xff
        val blue = color and 0xff
        val min = min(red, min(green, blue))
        val max = max(red, max(green, blue))
        return min >= 225 && max <= 253 && max - min <= 5
    }
}
