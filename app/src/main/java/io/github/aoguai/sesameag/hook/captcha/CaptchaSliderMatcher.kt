package io.github.aoguai.sesameag.hook.captcha

import android.graphics.Bitmap

/**
 * 拼图匹配器的 Bitmap 适配层：把 `Bitmap.getPixels` 包成核心算法要的像素读取回调。
 *
 * 返回类型直接复用 [CaptchaSliderMatcherCore.Result]，避免多一层无意义的拷贝。
 */
internal object CaptchaSliderMatcher {

    fun estimate(
        bitmap: Bitmap?,
        sliderScreenY: Float,
        bitmapScreenTop: Int,
        timeoutMs: Long,
        sourceLeftOverride: Int = -1,
    ): CaptchaSliderMatcherCore.Result {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return CaptchaSliderMatcherCore.Result.failure("invalid bitmap", 0L)
        }
        return CaptchaSliderMatcherCore.estimateOptimized(
            bitmap.width,
            bitmap.height,
            sliderScreenY,
            bitmapScreenTop,
            { left, top, width, height, pixels ->
                bitmap.getPixels(pixels, 0, width, left, top, width, height)
            },
            timeoutMs,
            sourceLeftOverride,
        )
    }

    /** 由历史记录/差异兜底直接构造的位移结果。 */
    fun synthetic(
        displacement: Int,
        method: String,
        score: Float,
        sourceLeft: Int,
        sourceTop: Int,
        templateWidth: Int,
        templateHeight: Int,
    ): CaptchaSliderMatcherCore.Result = CaptchaSliderMatcherCore.Result.success(
        displacement,
        displacement,
        score,
        method,
        0,
        0L,
        sourceLeft,
        sourceTop,
        sourceLeft + displacement,
        sourceTop,
        templateWidth,
        templateHeight,
    )

    /** 检测左侧源拼图块包围盒，返回 `[left, top, right, bottom]`；检测不到返回 null。 */
    fun detectPiece(
        bitmap: Bitmap?,
        sliderScreenY: Float,
        screenTop: Int,
        sourceLeft: Int,
    ): IntArray? {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        val piece = CaptchaSliderMatcherCore.detectPiece(
            bitmap.width,
            bitmap.height,
            sliderScreenY,
            screenTop,
            { left, top, width, height, pixels ->
                bitmap.getPixels(pixels, 0, width, left, top, width, height)
            },
            sourceLeft,
        ) ?: return null
        return intArrayOf(piece.left, piece.top, piece.right, piece.bottom)
    }
}
