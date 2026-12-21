package io.github.aoguai.sesameag.hook.captcha

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.RandomUtil
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 验证页面级滑动处理器（`BaseCaptchaHandler` + `Captcha1Handler` + `Captcha2Handler` 的合并版）。
 *
 * 负责处理**非 H5** 的老式验证页："向右滑动验证" / "拖动滑块" 文本 + 一个可拖动的滑块控件。
 * 与拼图方案的分工：
 * - 拼图方案（[CaptchaPuzzleSolver]）优先处理 H5 WebView 里的图片拼图；
 * - 本处理器只在这些页面里没有 WebView 时接管，把滑块一路拖到容器右端。
 *
 * GR 用 `SimpleXpathParser` / `ViewHierarchyAnalyzer` / `SimplePageManager` 做视图检索，
 * 这里按项目现状改为直接遍历视图树：省掉一整套 XPath 解析子系统，行为等价。
 */
internal object CaptchaPageHandler {
    private const val TAG = "CaptchaPageHandler"

    // 滑动参数配置
    private const val SLIDE_START_OFFSET = 25 // 滑动起始位置偏移量（像素）
    private const val SLIDE_END_MARGIN = 20 // 滑动结束位置距离右侧的边距（像素）
    private const val SLIDE_DURATION_MIN = 500L
    private const val SLIDE_DURATION_MAX = 600L

    // 滑动后延迟检查是否成功
    private const val POST_SLIDE_CHECK_DELAY_MS = 500L

    private const val SLIDE_VERIFY_TEXT = "向右滑动验证"
    private const val PUZZLE_VERIFY_TEXT = "拖动滑块"

    private val MAIN = Handler(Looper.getMainLooper())
    private val busy = AtomicBoolean(false)
    private val random = Random()

    private class SlideCoordinates(
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
    )

    /**
     * 处理当前 Activity 中的滑动验证页。
     *
     * @return true 表示本处理器已接管（无论最终是否滑成功），false 表示页面上没有滑动验证。
     */
    fun handleActivity(activity: Activity?): Boolean {
        if (activity == null || !CaptchaSettings.autoSlideEnabled) return false
        // 拼图方案正在接管时先让路，避免两套逻辑同时动一个页面。
        if (CaptchaPuzzleSolver.isHandling()) return false
        val decor = activity.window?.decorView ?: return false
        if (CaptchaPuzzleSolver.containsWebView(decor)) return false
        val slideText = findSlideText(decor) ?: return false
        if (!busy.compareAndSet(false, true)) {
            return true // 已经在处理，告知上层已接管，避免重复触发
        }
        Log.record("滑动验证🆘发现滑动验证文本:${slideText.text}")
        CaptchaRisk.detected(CaptchaRisk.Type.PAGE_SLIDER, "发现滑动验证文本:${slideText.text}")
        // 等待界面稳定后再动手（GR 在主线程 sleep 500ms，这里改成延后执行，不阻塞宿主主线程）。
        MAIN.postDelayed({ performSlide(activity, slideText) }, 500L)
        return true
    }

    private fun performSlide(activity: Activity, slideText: TextView) {
        try {
            val sliderView = findSliderView(slideText)
            if (sliderView == null) {
                Log.record("滑动验证🆘未能找到可操作的滑块视图，滑动无法执行。")
                CaptchaRisk.manual(CaptchaRisk.Type.PAGE_SLIDER, "未能找到可操作的滑块视图")
                busy.set(false)
                return
            }
            val coordinates = calculateSlideCoordinates(activity, sliderView)
            if (coordinates == null) {
                Log.record("滑动验证🆘计算滑动坐标失败，滑动无法执行。")
                Log.error(TAG, "滑动验证🆘计算滑动坐标失败，滑动无法执行。")
                CaptchaRisk.manual(CaptchaRisk.Type.PAGE_SLIDER, "计算滑动坐标失败")
                busy.set(false)
                return
            }
            val slideDuration = SLIDE_DURATION_MIN + RandomUtil.nextLong(SLIDE_DURATION_MAX, SLIDE_DURATION_MIN + 1)
            Log.record(
                "滑动验证🆘执行滑动: (${coordinates.startX.toInt()}, ${coordinates.startY.toInt()}) -> " +
                    "(${coordinates.endX.toInt()}, ${coordinates.endY.toInt()}) 时长 ${slideDuration}ms",
            )
            CaptchaMotionEventSimulator.simulateSwipe(
                sliderView,
                coordinates.startX,
                coordinates.startY,
                coordinates.endX,
                coordinates.endY,
                slideDuration,
            )
            MAIN.postDelayed({ verifyResult(activity) }, POST_SLIDE_CHECK_DELAY_MS)
        } catch (e: Exception) {
            Log.record("滑动验证🆘处理滑动验证码时发生错误: $e")
            Log.error(TAG, "滑动验证🆘处理滑动验证码时发生错误: $e")
            CaptchaRisk.manual(CaptchaRisk.Type.PAGE_SLIDER, "处理滑动验证时抛异常: ${e.javaClass.simpleName}")
            busy.set(false)
        }
    }

    private fun verifyResult(activity: Activity) {
        try {
            val decor = activity.window?.decorView
            val stillThere = decor != null && findSlideText(decor) != null
            if (stillThere) {
                Log.record("滑动验证🆘滑动后验证文本仍在，本次未通过")
                CaptchaRisk.failed(CaptchaRisk.Type.PAGE_SLIDER, "滑动后验证文本仍在")
            } else {
                Log.record("滑动验证✅验证文本已消失，处理完成")
                CaptchaRisk.verified(CaptchaRisk.Type.PAGE_SLIDER, "滑动后验证文本已消失")
            }
        } finally {
            busy.set(false)
        }
    }

    // ------------------------------------------------------------------ 视图检索

    /** 在视图树里找"向右滑动验证"/"拖动滑块"文本。 */
    private fun findSlideText(root: View): TextView? {
        if (root !is ViewGroup) return (root as? TextView)?.takeIf { matchesSlideText(it) }
        for (i in 0 until root.childCount) {
            val found = findSlideText(root.getChildAt(i))
            if (found != null) return found
        }
        return null
    }

    private fun matchesSlideText(view: TextView): Boolean {
        val text = view.text?.toString() ?: return false
        return text.contains(SLIDE_VERIFY_TEXT) || text.contains(PUZZLE_VERIFY_TEXT)
    }

    /**
     * 找可操作的滑块：验证页的滑块是容器里最靠左、比容器小、自身可点击的子视图。
     * GR 用 `ViewHierarchyAnalyzer` 做同样的定位，这里退化成按几何特征挑选。
     */
    private fun findSliderView(text: TextView): View? {
        var current: View? = text
        // 从文本视图往上找容器，直到容器里有"小一号且靠左"的子视图。
        var depth = 0
        while (current != null && depth < 6) {
            val parent = current.parent as? ViewGroup
            if (parent == null) {
                current = current.parent as? View
                depth++
                continue
            }
            val candidate = pickHandle(parent)
            if (candidate != null) return candidate
            current = parent
            depth++
        }
        return null
    }

    private fun pickHandle(container: ViewGroup): View? {
        val containerWidth = container.width
        val containerHeight = container.height
        if (containerWidth <= 0 || containerHeight <= 0) return null
        var best: View? = null
        var bestArea = 0
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i) ?: continue
            if (!child.isShown || child.width <= 0 || child.height <= 0) continue
            if (child is TextView && matchesSlideText(child)) continue
            if (child.width >= containerWidth * 0.8f) continue
            if (child.height > containerHeight) continue
            // 靠左半边才可能是滑块（轨道在右侧）
            val location = IntArray(2)
            val containerLocation = IntArray(2)
            child.getLocationOnScreen(location)
            container.getLocationOnScreen(containerLocation)
            val relativeLeft = location[0] - containerLocation[0]
            if (relativeLeft > containerWidth / 2) continue
            val area = child.width * child.height
            if (area > bestArea) {
                best = child
                bestArea = area
            }
        }
        return best
    }

    /** 计算滑动验证码的坐标参数。 */
    private fun calculateSlideCoordinates(activity: Activity, sliderView: View): SlideCoordinates? {
        // 获取滑动区域的整体容器（滑块的父容器）
        val slideContainer = sliderView.parent as? ViewGroup ?: return null

        // 获取屏幕尺寸信息
        val resources: android.content.res.Resources = activity.resources
        val displayMetrics: DisplayMetrics = resources.displayMetrics
        val screenWidth = displayMetrics.widthPixels

        // 计算滑动区域的边界
        val containerLocation = IntArray(2)
        slideContainer.getLocationOnScreen(containerLocation)
        val containerX = containerLocation[0]
        val containerWidth = slideContainer.width

        // 计算滑块位置
        val sliderLocation = IntArray(2)
        sliderView.getLocationOnScreen(sliderLocation)
        val sliderX = sliderLocation[0]
        val sliderY = sliderLocation[1]
        val sliderWidth = sliderView.width
        val sliderHeight = sliderView.height

        // 计算滑动起点（滑块中心稍微偏右，模拟手指按住滑块）
        val startXOffset = random.nextInt(7) - 3 // -3 到 3
        val startX = sliderX + sliderWidth / 2f + SLIDE_START_OFFSET + startXOffset
        val startYOffset = random.nextInt(5) - 2 // -2 到 2
        val startY = sliderY + sliderHeight / 2f + startYOffset

        // 计算滑动终点
        val containerRightEdge = containerX + containerWidth
        val maxEndX = screenWidth - 50f // 距离屏幕右边缘 50 像素

        val endXOffset = random.nextInt(11) - 5 // -5 到 5
        // 终点全程用 Float 运算，与 SlideCoordinates 的字段类型保持一致。
        var endX = (containerRightEdge - SLIDE_END_MARGIN + endXOffset).toFloat()

        // 确保滑动终点不超过屏幕边界
        if (endX > maxEndX) {
            endX = maxEndX
            Log.record("滑动验证🆘调整滑动终点以适配屏幕边界")
        }

        // 确保滑动距离足够（至少滑块宽度的 1.5 倍）
        val minSlideDistance = sliderWidth * 1.5f
        val actualSlideDistance = endX - startX
        if (actualSlideDistance < minSlideDistance) {
            val minDistanceOffset = random.nextInt(7) - 3 // -3 到 3
            endX = startX + minSlideDistance + minDistanceOffset
        }

        return SlideCoordinates(startX, startY, endX, startY) // 保持水平滑动
    }
}
