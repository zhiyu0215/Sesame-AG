package io.github.aoguai.sesameag.hook.captcha

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.RandomUtil
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * 拼图滑块的触摸序列：按下、按时间推进的移动、精确停在终点、抬起，全程主线程 postDelayed 排队，不阻塞。
 *
 * 坐标传屏幕绝对值，内部按目标视图当前位置换算成视图内坐标（WebView 不在屏幕原点，直接传绝对坐标会偏）。
 *
 * 轨迹不是匀速直线：真手指按下后会先停一下、起步快、临近终点减速、末尾有轻微过冲再回正、抬起前也会停顿，
 * 采样间隔和纵向抖动也带随机。匀速直线加等间隔事件是这类验证码最容易识别的特征
 * （实测位移误差只有 1px 却始终不通过，说明卡的是轨迹判定而不是位置）。
 *
 * 中途窗口消失/移动/被取消会立即结束并回调 false；只有 DOWN、MOVE、UP 全部被视图接收才回调 true。
 * 按下就被拒绝时回调的原因单独标成 [REASON_DOWN_REJECTED]，调用方据此不把这次算作一次尝试。
 */
internal object CaptchaSwipe {
    private const val TAG = "CaptchaSwipe"

    const val REASON_FINISHED = "INPUT_FINISHED"
    const val REASON_INPUT_REJECTED = "INPUT_REJECTED"
    const val REASON_DOWN_REJECTED = "DOWN_REJECTED"
    const val REASON_WINDOW_UNAVAILABLE = "WINDOW_UNAVAILABLE"
    const val REASON_CANCELLED = "CANCELLED"

    fun interface Completion {
        fun onDone(sent: Boolean, reason: String)
    }

    private val MAIN: Handler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var active: Swipe? = null

    /** 只读诊断脚本：记录页面收到的触摸要点（trusted/force/radius），并给当前条数打一个读取标记。 */
    private const val JS_WATCH =
        "(function(){try{window.__sxT=window.__sxT||[];" +
            "if(!window.__sxW){window.__sxW=1;var f=function(e){try{var t=e.changedTouches||[];for(var i=0;i<t.length;i++){var c=t[i];" +
            "window.__sxT.push(e.type.charAt(5)+'|'+c.clientX.toFixed(1)+','+c.clientY.toFixed(1)+'|'+e.timeStamp.toFixed(0)" +
            "+'|'+(e.isTrusted?1:0)+'|'+(c.force||0).toFixed(2)+'|'+(c.radiusX||0).toFixed(1)+'|'+(c.radiusY||0).toFixed(1));}" +
            "if(window.__sxT.length>600)window.__sxT.splice(0,300);}catch(x){}};" +
            "['touchstart','touchmove','touchend','touchcancel'].forEach(function(n){document.addEventListener(n,f,true);});}" +
            "window.__sxM=(window.__sxT||[]).length;}catch(x){}})()"

    /** 只读诊断脚本：只汇总标记之后新增的触摸（多半就是用户手动那一次）。 */
    private const val JS_TAIL =
        "(function(){try{var a=window.__sxT||[];var m=window.__sxM||0;var b=a.slice(m);window.__sxM=a.length;" +
            "var g=[],xs=[],pv=null,tr=0;for(var i=0;i<b.length;i++){var p=b[i].split('|');if(p[3]==='1')tr++;" +
            "if(p[0]!=='m')continue;var t=+p[2];if(pv!==null){var d=t-pv;if(d>=0)g.push(Math.round(d));}pv=t;xs.push(p[1]);}" +
            "var mn=9999,mx=0;for(var i=0;i<g.length;i++){if(g[i]<mn)mn=g[i];if(g[i]>mx)mx=g[i];}" +
            "if(!b.length)return '';" +
            "return JSON.stringify({n:b.length,moves:xs.length,trusted:tr,dtMin:mn,dtMax:mx,dt:g.slice(0,12)," +
            "first:b.slice(0,3),last:b.slice(-3)});}catch(x){return 'ERR '+x}})()"

    /**
     * 诊断用（自动方案失败后调用）：把后续触摸事件延时读回来，用于和自动轨迹对比。
     * 只读页面事件，不产生任何触摸，也不参与验证。
     */
    fun captureAfterFailure(target: View?) {
        if (target == null) return
        val run = Runnable {
            if (!callJs(target, JS_WATCH, null)) return@Runnable
            for (delay in longArrayOf(6_000L, 20_000L, 45_000L)) {
                MAIN.postDelayed({ callJs(target, JS_TAIL, "拼图验证🖐️后续(手动)触摸: ") }, delay)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run.run() else MAIN.post(run)
    }

    /**
     * 调页面的 evaluateJavascript：触摸目标是 WebViewInternalForM（转发用的 View），
     * 真正执行 JS 的是它 getImpl() 返回的 IWebView，所以两处都要找。
     */
    private fun callJs(target: View, js: String, prefix: String?): Boolean = try {
        var evaluator: Any = target
        var method = findJsMethod(evaluator.javaClass)
        if (method == null) {
            val impl = invokeNoArg(target, "getImpl")
            if (impl != null) {
                val implMethod = findJsMethod(impl.javaClass)
                if (implMethod != null) {
                    evaluator = impl
                    method = implMethod
                }
            }
        }
        if (method == null) {
            false
        } else {
            var callback: Any? = null
            val types = method.parameterTypes
            if (types.size > 1 && types[1].isInterface) {
                callback = Proxy.newProxyInstance(
                    types[1].classLoader,
                    arrayOf(types[1]),
                ) { proxy, invoked, args ->
                    when (invoked.name) {
                        "equals" -> args != null && args.size == 1 && proxy === args[0]
                        "hashCode" -> System.identityHashCode(proxy)
                        "toString" -> "SesameJs"
                        "onReceiveValue" -> {
                            if (args != null && args.size == 1 && args[0] != null && args[0] != "\"\"") {
                                Log.i(TAG, (prefix ?: "拼图验证🖐️: ") + unquote(args[0]))
                            }
                            null
                        }
                        else -> null
                    }
                }
            }
            method.invoke(evaluator, js, callback)
            true
        }
    } catch (t: Throwable) {
        false
    }

    /** evaluateJavascript 返回的是 JSON 字符串字面量，去掉外层引号并反转义，日志更好读。 */
    private fun unquote(value: Any?): String {
        var text = value.toString()
        if (text.length > 1 && text.first() == '"' && text.last() == '"') {
            text = text.substring(1, text.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
        }
        return text
    }

    private fun invokeNoArg(owner: Any, name: String): Any? {
        var current: Class<*>? = owner.javaClass
        while (current != null && current != Any::class.java) {
            try {
                val method = current.getDeclaredMethod(name)
                method.isAccessible = true
                return method.invoke(owner)
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    private fun findJsMethod(clazz: Class<*>): Method? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (method in current.declaredMethods) {
                val types = method.parameterTypes
                if (method.name == "evaluateJavascript" && types.size == 2 && types[0] == String::class.java) {
                    runCatching { method.isAccessible = true }
                    return method
                }
            }
            current = current.superclass
        }
        return null
    }

    /** 任意线程可调；实际在主线程开始。 */
    fun start(
        target: View?,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        duration: Long,
        arc: Float,
        completion: Completion?,
    ) {
        if (target == null) {
            completion?.onDone(false, REASON_WINDOW_UNAVAILABLE)
            return
        }
        val begin = Runnable {
            active?.finish(false, REASON_CANCELLED)
            val swipe = Swipe(target, startX, startY, endX, endY, maxOf(500L, duration), arc, completion)
            active = swipe
            swipe.begin()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) begin.run() else MAIN.post(begin)
    }

    private class Swipe(
        target: View,
        private val startX: Float,
        private val startY: Float,
        private val endX: Float,
        private val endY: Float,
        private val duration: Long,
        arc: Float,
        private val completion: Completion?,
    ) {
        private val targetRef = WeakReference(target)
        private val target: View? get() = targetRef.get()

        private val origin = IntArray(2)
        private val location = IntArray(2)

        /** 依次为 {相对按下时刻的延迟ms, 屏幕x, 屏幕y}。 */
        private val steps: Array<FloatArray>

        /** 最后一帧移动之后、抬起之前还要停多久。 */
        private val tail: Long

        private var downTime = 0L
        private var down = false
        private var done = false

        init {
            val hold = 60L + RandomUtil.nextInt(0, 80)
            tail = 45L + RandomUtil.nextInt(0, 70)
            steps = buildPath(startX, startY, endX, endY, duration, arc, hold, tail)
        }

        private fun available(): Boolean {
            val view = target
            if (done || active !== this || view == null || !view.isAttachedToWindow ||
                !view.isShown || !view.isEnabled
            ) {
                return false
            }
            view.getLocationOnScreen(location)
            return !down || (origin[0] == location[0] && origin[1] == location[1])
        }

        fun begin() {
            val view = target
            if (view == null || !available()) {
                finish(false, REASON_WINDOW_UNAVAILABLE)
                return
            }
            view.getLocationOnScreen(origin)
            MAIN.postDelayed(this::startDown, 60L)
        }

        private fun startDown() {
            val view = target
            if (view == null || !available()) {
                finish(false, REASON_WINDOW_UNAVAILABLE)
                return
            }
            downTime = SystemClock.uptimeMillis()
            down = true
            if (!send(MotionEvent.ACTION_DOWN, startX - origin[0], startY - origin[1], 0f)) {
                finish(false, REASON_DOWN_REJECTED)
                return
            }
            for (step in steps) {
                MAIN.postDelayed({ moveTo(step) }, step[0].toLong())
            }
            MAIN.postDelayed(this::up, steps.last()[0].toLong() + tail)
        }

        private fun moveTo(step: FloatArray) {
            val view = target
            if (done) return
            if (view == null || !available()) {
                finish(false, REASON_WINDOW_UNAVAILABLE)
                return
            }
            val now = SystemClock.uptimeMillis()
            val progress = minOf(1f, (now - downTime) / duration.toFloat())
            if (!send(MotionEvent.ACTION_MOVE, step[1] - origin[0], step[2] - origin[1], progress)) {
                finish(false, REASON_INPUT_REJECTED)
            }
        }

        private fun up() {
            val view = target
            if (done) return
            if (view == null || !available()) {
                finish(false, REASON_WINDOW_UNAVAILABLE)
                return
            }
            val accepted = send(MotionEvent.ACTION_UP, endX - origin[0], endY - origin[1], 1f)
            down = false
            finish(accepted, if (accepted) REASON_FINISHED else REASON_INPUT_REJECTED)
        }

        private fun send(action: Int, localX: Float, localY: Float, progress: Float): Boolean {
            val view = target ?: return false
            val eventTime = SystemClock.uptimeMillis()
            val properties = arrayOf(
                MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply {
                    x = localX
                    y = localY
                    // 按实机抓到的真手指样本对齐：按下到抬起前压力恒为 1.00，抬起为 0。
                    pressure = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) 0f else 1f
                    size = 0.8f
                    toolMajor = 36f
                    toolMinor = 36f
                },
            )
            val event = MotionEvent.obtain(
                downTime,
                eventTime,
                action,
                1,
                properties,
                coords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
            return try {
                view.dispatchTouchEvent(event)
            } catch (t: Throwable) {
                Log.printStackTrace(TAG, "派发事件失败", t)
                false
            } finally {
                event.recycle()
            }
        }

        fun finish(success: Boolean, reason: String) {
            if (done) return
            done = true
            if (down) {
                // 手指还按着就结束：补一个 CANCEL，避免宿主以为一直按着
                send(MotionEvent.ACTION_CANCEL, endX - origin[0], endY - origin[1], 1f)
                down = false
            }
            if (active === this) active = null
            completion?.onDone(success, reason)
        }

        companion object {
            /**
             * 生成一条“像人拖出来”的轨迹：采样间隔本身就不均匀（8–21ms，偶尔掉一帧），
             * 速度按“起步加速→中段匀速→临近终点减速→最后几乎停下再松手”随真实经过时间累加，
             * 纵向是带随机游走的轻微抖动而非固定弧线，x 单调推进不回退，最后一帧精确落在终点。
             */
            private fun buildPath(
                startX: Float,
                startY: Float,
                endX: Float,
                endY: Float,
                duration: Long,
                arc: Float,
                hold: Long,
                tail: Long,
            ): Array<FloatArray> {
                val moveMs = maxOf(260L, duration - hold - tail)
                val times = ArrayList<Long>()
                var at = 0L
                while (at < moveMs && times.size < 120) {
                    at += RandomUtil.nextInt(8, 21)
                    if (RandomUtil.nextInt(0, 9) == 0) {
                        at += RandomUtil.nextInt(6, 14) // 偶尔掉一帧
                    }
                    if (at > moveMs) at = moveMs
                    times.add(at)
                }
                if (times.isEmpty()) times.add(moveMs)
                val count = times.size
                val ratio = motionProfile(times, moveMs)
                val steps = ArrayList<FloatArray>(count)
                var drift = 0f
                for (i in 0 until count) {
                    val p = (i + 1) / count.toFloat()
                    var x = startX + (endX - startX) * ratio[i]
                    drift += ((RandomUtil.nextDouble() - 0.5) * 1.1).toFloat()
                    if (drift > 2.6f) drift = 2.6f else if (drift < -2.6f) drift = -2.6f
                    var y = startY + drift + (Math.sin(Math.PI * p) * arc * 0.15f).toFloat()
                    if (i == count - 1) {
                        x = endX
                        y = endY
                    }
                    steps.add(floatArrayOf((hold + times[i]).toFloat(), x, y))
                }
                return steps.toTypedArray()
            }

            /**
             * 位移比例曲线：按每段“实际经过的时间 × 该时刻的速度”累加，保证 x 随时间单调推进到终点。
             * 前 16% 加速、16–58% 匀速、58–93% 减速，最后 7% 几乎停下（松手前的自然停顿）。
             */
            private fun motionProfile(times: ArrayList<Long>, moveMs: Long): FloatArray {
                val count = times.size
                val weight = FloatArray(count)
                var total = 0f
                var prev = 0L
                for (i in 0 until count) {
                    val now = times[i]
                    val mid = ((prev + now) * 0.5f) / moveMs.toFloat()
                    val speed = when {
                        mid < 0.16f -> 0.25f + 0.75f * (mid / 0.16f) // 起步加速
                        mid < 0.58f -> 1f // 中段匀速
                        mid < 0.93f -> {
                            val r = (mid - 0.58f) / 0.35f
                            1f - 0.78f * Math.pow(r.toDouble(), 1.35).toFloat() // 临近终点减速
                        }
                        else -> 0.12f // 松手前几乎停下
                    }
                    weight[i] = speed * (now - prev)
                    total += weight[i]
                    prev = now
                }
                val ratio = FloatArray(count)
                var sum = 0f
                for (i in 0 until count) {
                    sum += weight[i]
                    ratio[i] = if (total <= 0f) 1f else minOf(1f, sum / total)
                }
                ratio[count - 1] = 1f
                return ratio
            }
        }
    }
}
