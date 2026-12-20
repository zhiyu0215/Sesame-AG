package io.github.aoguai.sesameag.hook.captcha

import android.app.Dialog
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.RiskReport
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ThreadLocalRandom

/**
 * 验证弹窗内的滑块驱动：按**能力**而不是版本选择提交方式。
 *
 * - 模式 A：视图有 `u/t/C` + 无参 `k()`，写字段后直接调 `k()` 提交，不产生手势；
 * - 模式 B：视图有 `n/m/v`，按旧版取值写字段，再把混淆 Runnable `r0` 交给 `ThreadPoolFrame` 执行；
 * - 兜底：都匹配不上时复用 `MotionEventSimulator` 直接拖。
 *
 * 这样 10.6.59~10.8.x 之间字段结构变化的版本不会静默失效。
 */
internal object CaptchaDirectDriver {
    private const val TAG = "CaptchaDirectDriver"

    private val MAIN = Handler(Looper.getMainLooper())

    /** 每个弹窗最多自动提交次数：首次成功弹窗即关闭；只有确实失败、验证码刷新后才允许第二次。 */
    private const val MAX_DIRECT_SUBMIT_ATTEMPTS = 2

    /** 同一弹窗两次自动提交的最小间隔，避免重复提交产生多次成功回执。 */
    private const val DIRECT_SUBMIT_DEBOUNCE_MS = 1200L

    /** show() 返回时验证视图往往还没布局完成、验证数据也未注入，需要轮询等待就绪。 */
    private const val SLIDER_READY_POLL_INTERVAL_MS = 200L
    private const val SLIDER_READY_MAX_POLLS = 25

    private val submitAttempts = Collections.synchronizedMap(WeakHashMap<Any, Int>())
    private val lastSubmitAt = Collections.synchronizedMap(WeakHashMap<Any, Long>())
    private val scheduled = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())

    enum class SliderMode { NEW, LEGACY, UNKNOWN }

    // ------------------------------------------------------------------ 驱动

    /** 能力优先选择驱动方式。 */
    fun driveSlider(view: View): Boolean = when (detectSliderMode(view)) {
        SliderMode.NEW -> {
            prepareNewMode(view)
            CaptchaReflect.call(view, "k")
            Log.i(TAG, "模式A: 已写入 u=true, t=2050, C=随机时长并触发 k()")
            true
        }
        SliderMode.LEGACY -> driveLegacy(view)
        SliderMode.UNKNOWN -> fallbackSwipe(view, "未匹配 u/t/C 或 n/m/v")
    }

    fun detectSliderMode(view: View?): SliderMode {
        if (view == null) return SliderMode.UNKNOWN
        val clazz = view.javaClass
        val newMode = matchesType(CaptchaReflect.findField(clazz, "u"), Boolean::class.javaPrimitiveType, java.lang.Boolean::class.java) &&
            matchesType(CaptchaReflect.findField(clazz, "t"), Int::class.javaPrimitiveType, Integer::class.java) &&
            matchesType(CaptchaReflect.findField(clazz, "C"), Long::class.javaPrimitiveType, java.lang.Long::class.java) &&
            findNoArgMethod(clazz, "k") != null
        if (newMode) return SliderMode.NEW
        val legacyMode = matchesType(CaptchaReflect.findField(clazz, "n"), Boolean::class.javaPrimitiveType, java.lang.Boolean::class.java) &&
            matchesType(CaptchaReflect.findField(clazz, "m"), Int::class.javaPrimitiveType, Integer::class.java) &&
            matchesType(CaptchaReflect.findField(clazz, "v"), Long::class.javaPrimitiveType, java.lang.Long::class.java)
        return if (legacyMode) SliderMode.LEGACY else SliderMode.UNKNOWN
    }

    /** 模式 A：u=boolean 完成标记, t=int eventFlag, C=long 拖动时长。 */
    private fun prepareNewMode(view: View) {
        CaptchaReflect.writeField(view, "u", true)
        CaptchaReflect.writeField(view, "t", 2050)
        CaptchaReflect.writeField(view, "C", ThreadLocalRandom.current().nextLong(1800L, 5000L))
    }

    /**
     * 模式 B：写 n/m/v 后 `new r0(view)` 提交到 `ThreadPoolFrame.a().g(Runnable)`；
     * ThreadPoolFrame 不可用时退回视图类上的静态入口 `a(view)`。
     */
    private fun driveLegacy(view: View): Boolean {
        val runnable = createSlideRunnable(view)
        val pool = if (runnable == null) null else resolveThreadPoolFrame()
        if (runnable != null && pool != null) {
            val submit = findRunnableSink(pool.javaClass)
            if (submit != null) {
                val duration = prepareLegacyFields(view)
                if (CaptchaReflect.invoke(pool, submit, runnable) != null || submit.returnType == Void.TYPE) {
                    Log.i(TAG, "模式B: 已写入 n=true, m=2050, v=${duration}ms 并交由 ThreadPoolFrame 执行")
                    return true
                }
                Log.i(TAG, "ThreadPoolFrame 投递失败，尝试静态滑动入口")
            }
        }
        val staticSlide = findLegacyStaticSlide(view)
        if (staticSlide != null) {
            val duration = prepareLegacyFields(view)
            if (CaptchaReflect.invoke(null, staticSlide, view) != null || staticSlide.returnType == Void.TYPE) {
                Log.error(TAG, "模式B: ThreadPoolFrame 不可用，已调用静态滑动入口 a(view), v=${duration}ms")
                return true
            }
        }
        return fallbackSwipe(view, "ThreadPoolFrame/Runnable 不可用")
    }

    /** 按旧版滑动驱动的取值写入 n/m/v，返回本次随机拖动时长。 */
    private fun prepareLegacyFields(view: View): Long {
        val duration = ThreadLocalRandom.current().nextLong(1800L, 3000L)
        CaptchaReflect.writeField(view, "n", true)
        CaptchaReflect.writeField(view, "m", 2050)
        CaptchaReflect.writeField(view, "v", duration)
        return duration
    }

    private fun createSlideRunnable(view: View): Runnable? {
        val classLoader = PuzzleCaptchaHook.classLoader() ?: return null
        for (className in PuzzleCaptchaHook.SLIDE_RUNNABLE_CLASSES) {
            val clazz = CaptchaReflect.classByName(classLoader, className) ?: continue
            if (!Runnable::class.java.isAssignableFrom(clazz)) continue
            for (constructor in CaptchaReflect.constructors(clazz)) {
                val types = constructor.parameterTypes
                if (types.size != 1 || !types[0].isInstance(view)) continue
                val instance = CaptchaReflect.construct(clazz, view)
                if (instance is Runnable) return instance
            }
        }
        return null
    }

    private fun resolveThreadPoolFrame(): Any? {
        val classLoader = PuzzleCaptchaHook.classLoader() ?: return null
        for (className in PuzzleCaptchaHook.THREAD_POOL_FRAME_CLASSES) {
            val clazz = CaptchaReflect.classByName(classLoader, className) ?: continue
            invokeStaticFactory(clazz)?.let { return it }
        }
        return null
    }

    /** 优先无参静态方法 `a()`，否则取任意返回自身类型的无参静态工厂。 */
    private fun invokeStaticFactory(clazz: Class<*>): Any? {
        var fallback: Any? = null
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (method in current.declaredMethods) {
                if (!Modifier.isStatic(method.modifiers)) continue
                if (method.parameterTypes.isNotEmpty()) continue
                if (!clazz.isAssignableFrom(method.returnType)) continue
                method.isAccessible = true
                val instance = runCatching { method.invoke(null) }.getOrNull() ?: continue
                if (method.name == "a") return instance
                if (fallback == null) fallback = instance
            }
            current = current.superclass
        }
        return fallback
    }

    /** 实例方法 `g(Runnable)`：优先同名方法，否则取返回 void 且只接收 Runnable/Object 的实例方法。 */
    private fun findRunnableSink(clazz: Class<*>): Method? {
        var fallback: Method? = null
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (method in current.declaredMethods) {
                if (Modifier.isStatic(method.modifiers)) continue
                if (method.parameterTypes.size != 1) continue
                val param = method.parameterTypes[0]
                if (param != Runnable::class.java && param != Any::class.java) continue
                if (method.name == "g") return method
                if (fallback == null && method.returnType == Void.TYPE) fallback = method
            }
            current = current.superclass
        }
        return fallback
    }

    /** 10.6.66 之前的静态入口：视图类上的 `a(视图)` 方法。 */
    private fun findLegacyStaticSlide(view: View): Method? {
        var current: Class<*>? = view.javaClass
        while (current != null && current != Any::class.java) {
            for (method in current.declaredMethods) {
                if (method.name != "a" || !Modifier.isStatic(method.modifiers)) continue
                val types = method.parameterTypes
                if (types.size == 1 && types[0].isInstance(view)) return method
            }
            current = current.superclass
        }
        return null
    }

    private fun fallbackSwipe(view: View, reason: String): Boolean {
        val swiped = swipeView(view)
        Log.error(TAG, "降级 MotionEvent 滑动: $reason -> ${if (swiped) "已触发" else "失败"}")
        return swiped
    }

    /** 兜底：视图从 5% 拖到 95%，视图不可用时退回直接 dispatchTouchEvent。 */
    private fun swipeView(view: View): Boolean {
        if (view.width <= 0 || view.height <= 0) return false
        val startX = view.width * 0.05f
        val endX = view.width * 0.95f
        val y = view.height / 2f
        val duration = ThreadLocalRandom.current().nextLong(300L, 600L)
        if (view.isShown && view.isEnabled) {
            CaptchaMotionEventSimulator.simulateSwipe(view, startX, y, endX, y, duration)
            return true
        }
        return dispatchSwipeDirect(view, startX, y, endX, y, duration)
    }

    private fun dispatchSwipeDirect(
        view: View,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        duration: Long,
    ): Boolean = try {
        val downTime = SystemClock.uptimeMillis()
        MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, startX, startY, 0).let {
            view.dispatchTouchEvent(it)
            it.recycle()
        }
        val steps = 12
        for (i in 1..steps) {
            val eventTime = downTime + duration * i / steps
            val x = startX + (endX - startX) * i / steps
            val y = startY + (endY - startY) * i / steps
            MotionEvent.obtain(downTime, eventTime, MotionEvent.ACTION_MOVE, x, y, 0).let {
                view.dispatchTouchEvent(it)
                it.recycle()
            }
        }
        MotionEvent.obtain(downTime, downTime + duration, MotionEvent.ACTION_UP, endX, endY, 0).let {
            view.dispatchTouchEvent(it)
            it.recycle()
        }
        true
    } catch (t: Throwable) {
        Log.printStackTrace("$TAG#手势滑动失败", t)
        false
    }

    // ------------------------------------------------------------------ 自动提交调度

    /**
     * 安排一次自动提交：先做去重与次数限制，再等待验证视图就绪后提交。
     *
     * @return true 表示本次调用已接管（等待中或已提交），false 表示保留原提示处理
     */
    fun scheduleDirectSubmit(dialog: Any?, view: View?): Boolean {
        if (dialog == null || view == null) return false
        val count = submitAttempts[dialog] ?: 0
        if (count >= MAX_DIRECT_SUBMIT_ATTEMPTS) {
            Log.i(TAG, "自动提交已达上限 $MAX_DIRECT_SUBMIT_ATTEMPTS 次，保留手动验证")
            RiskReport.report(
                result = RiskReport.Result.MANUAL_REQUIRED,
                rpc = "CaptchaDirectSubmit",
                note = "自动提交已达上限 $MAX_DIRECT_SUBMIT_ATTEMPTS 次，需人工完成验证",
            )
            return false
        }
        val now = SystemClock.uptimeMillis()
        val last = lastSubmitAt[dialog]
        if (last != null && now - last < DIRECT_SUBMIT_DEBOUNCE_MS) {
            Log.i(TAG, "距上次自动提交 ${now - last}ms，跳过重复提交")
            return true
        }
        if (scheduled.put(dialog, true) != null) return true
        waitForSliderReady(dialog, view, 0)
        return true
    }

    private fun waitForSliderReady(dialog: Any, view: View, poll: Int) {
        // 中间版 CaptchaDialog.show() 返回时窗口还没真正显示（内部异步 show），未显示也继续轮询到超时。
        val showing = dialog !is Dialog || dialog.isShowing
        if (showing && isSliderReady(view)) {
            scheduled.remove(dialog)
            if (markSubmitted(dialog)) {
                Log.i(TAG, "验证视图已就绪（等待 ${poll * SLIDER_READY_POLL_INTERVAL_MS}ms），开始提交")
                tryDirectSubmit(dialog, view)
            }
            return
        }
        if (poll >= SLIDER_READY_MAX_POLLS) {
            scheduled.remove(dialog)
            if (!showing) {
                Log.i(TAG, "验证弹窗始终未显示，放弃自动提交（等待 ${poll * SLIDER_READY_POLL_INTERVAL_MS}ms）")
                return
            }
            // 超时后仅在视图已有宽高时按现状提交，避免彻底放弃自动验证。
            val usable = view.width > 0 && view.height > 0
            Log.error(TAG, "等待验证视图就绪超时${if (usable) "，按当前状态提交" else "，放弃自动提交"}")
            if (usable && markSubmitted(dialog)) tryDirectSubmit(dialog, view)
            return
        }
        MAIN.postDelayed({ waitForSliderReady(dialog, view, poll + 1) }, SLIDER_READY_POLL_INTERVAL_MS)
    }

    /** 记一次提交尝试并刷新时间戳；已达上限时返回 false。 */
    private fun markSubmitted(dialog: Any): Boolean {
        val count = submitAttempts[dialog] ?: 0
        if (count >= MAX_DIRECT_SUBMIT_ATTEMPTS) return false
        submitAttempts[dialog] = count + 1
        lastSubmitAt[dialog] = SystemClock.uptimeMillis()
        return true
    }

    /** 视图就绪判定：必须已附着、可见且有尺寸；回调/验证数据字段存在但为空时继续等待。 */
    private fun isSliderReady(view: View?): Boolean {
        if (view == null || !view.isAttachedToWindow || !view.isShown) return false
        if (view.width <= 0 || view.height <= 0) return false
        return fieldLoaded(view, "w", "x", "B")
    }

    private fun fieldLoaded(view: View, vararg names: String): Boolean {
        for (name in names) {
            if (CaptchaReflect.findField(view.javaClass, name) == null) continue
            val value = CaptchaReflect.readField(view, name)
            if (value == null) return false
            if (value is CharSequence && value.isEmpty()) return false
        }
        return true
    }

    /** 按能力驱动滑块并提交（模式 A / B / 兜底），调用前需保证视图已就绪。 */
    private fun tryDirectSubmit(dialog: Any, view: View?): Boolean {
        if (view == null) return false
        val count = submitAttempts[dialog] ?: 0
        val mode = detectSliderMode(view)
        val submitted = driveSlider(view)
        Log.i(
            TAG,
            "自动提交: 模式=$mode${if (submitted) "，已触发" else "，失败"}，第 $count 次" +
                "（u=${fieldType(view.javaClass, "u")}, t=${fieldType(view.javaClass, "t")}, " +
                "C=${fieldType(view.javaClass, "C")}, n=${fieldType(view.javaClass, "n")}, " +
                "m=${fieldType(view.javaClass, "m")}, v=${fieldType(view.javaClass, "v")}）",
        )
        if (!submitted) {
            // 字段结构和兜底手势都不支持：不关闭弹窗，先交给拼图手势方案，做不了再提示手动完成。
            if (!PuzzleCaptchaHook.armPuzzle(dialog, view, "自动提交失败")) {
                PuzzleCaptchaHook.reportManualNeeded(dialog, "自动提交失败")
            }
        } else {
            // 服务端拒绝时弹窗会保留并刷新出新图：几秒后仍在说明模式 A 没通过，按顺序转拼图手势方案。
            MAIN.postDelayed({
                if (dialog is Dialog && dialog.isShowing) {
                    Log.i(TAG, "模式A提交后验证窗口仍在，转拼图手势方案")
                    if (!PuzzleCaptchaHook.armPuzzle(dialog, view, "模式A未通过")) {
                        PuzzleCaptchaHook.reportManualNeeded(dialog, "模式A未通过")
                    }
                }
            }, 3000L)
        }
        return submitted
    }

    // ------------------------------------------------------------------ 小工具

    private fun matchesType(field: Field?, primitive: Class<*>?, boxed: Class<*>?): Boolean =
        field != null && (field.type == primitive || field.type == boxed)

    private fun fieldType(clazz: Class<*>, name: String): String =
        CaptchaReflect.findField(clazz, name)?.type?.simpleName ?: "缺失"

    private fun findNoArgMethod(clazz: Class<*>, name: String): Method? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (method in current.declaredMethods) {
                if (method.name == name && method.parameterTypes.isEmpty()) return method
            }
            current = current.superclass
        }
        return null
    }
}
