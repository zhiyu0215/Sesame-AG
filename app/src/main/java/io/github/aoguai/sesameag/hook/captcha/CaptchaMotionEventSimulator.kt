package io.github.aoguai.sesameag.hook.captcha

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.RandomUtil

/**
 * 模拟一次从起点到终点的滑动。
 *
 * 用于页面级验证码处理器（[CaptchaPageHandler]）的兜底路径：当弹窗内的原生滑块字段无法定位时，
 * 直接在视图上派发按下 / 移动 / 抬起事件。
 *
 * 所有事件都通过主线程 Handler 排程发送，阻塞式等待会卡住宿主主线程。
 */
internal object CaptchaMotionEventSimulator {
    private const val TAG = "CaptchaMotionEventSimulator"
    private val MAIN_HANDLER by lazy { Handler(Looper.getMainLooper()) }

    private const val STEPS = 15

    fun simulateSwipe(
        view: View,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        duration: Long = 800L,
    ) {
        MAIN_HANDLER.post {
            Log.i(
                TAG,
                "准备在视图 ${view.javaClass.simpleName} 上模拟滑动: ($startX, $startY) -> ($endX, $endY) 时长 ${duration}ms",
            )
            if (!view.isShown || !view.isEnabled) {
                Log.e(TAG, "滑动失败: 目标视图不可见或未启用")
                return@post
            }
            val downTime = SystemClock.uptimeMillis()
            runCatching {
                dispatchTouchEvent(view, MotionEvent.ACTION_DOWN, startX, startY, downTime, downTime)
                // 按下后短暂停顿，更接近真实操作；这里用延迟发送替代线程休眠。
                val hold = RandomUtil.nextLong(30L, 80L)
                val stepDuration = ((duration - 100L) / STEPS).coerceAtLeast(1L)
                val xStep = (endX - startX) / STEPS
                val yStep = (endY - startY) / STEPS
                for (i in 1..STEPS) {
                    val offset = hold + stepDuration * i
                    MAIN_HANDLER.postDelayed({
                        if (!view.isShown || !view.isEnabled) {
                            Log.e(TAG, "滑动中断: 目标视图不可见或未启用")
                            return@postDelayed
                        }
                        val currentX = startX + xStep * i + RandomUtil.nextInt(-3, 4)
                        val currentY = startY + yStep * i + RandomUtil.nextInt(-2, 3)
                        dispatchTouchEvent(
                            view,
                            MotionEvent.ACTION_MOVE,
                            currentX,
                            currentY,
                            downTime,
                            downTime + offset,
                        )
                    }, offset)
                }
                val upTime = hold + stepDuration * STEPS
                MAIN_HANDLER.postDelayed({
                    if (view.isShown && view.isEnabled) {
                        dispatchTouchEvent(
                            view,
                            MotionEvent.ACTION_UP,
                            endX,
                            endY,
                            downTime,
                            downTime + upTime,
                        )
                        Log.i(TAG, "模拟滑动事件序列发送完毕")
                    }
                }, upTime)
            }.onFailure {
                Log.e(TAG, "派发触摸事件时发生异常: ${it.message}")
            }
        }
    }

    /** 创建并派发单个触摸事件。 */
    private fun dispatchTouchEvent(
        view: View,
        action: Int,
        x: Float,
        y: Float,
        downTime: Long,
        eventTime: Long,
    ) {
        val properties = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_FINGER
            },
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = 1f
                size = 1f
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
        try {
            view.dispatchTouchEvent(event)
        } catch (t: Throwable) {
            Log.printStackTrace(TAG, "派发触摸事件失败", t)
        } finally {
            event.recycle()
        }
    }
}
