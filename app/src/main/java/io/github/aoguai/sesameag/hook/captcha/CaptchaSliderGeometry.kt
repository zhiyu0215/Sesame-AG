package io.github.aoguai.sesameag.hook.captcha

/**
 * 把图像位移映射到滑动轨道所在的同一套物理像素坐标。
 *
 * 匹配器读的是按视图物理像素渲染的位图，手势坐标同样按物理像素派发，
 * 这里只做“位移 → 轨道内位移”的钳制，不能再按图像/轨道宽度做一次缩放，
 * 否则滑块会停在缺口之前或之后。
 */
internal object CaptchaSliderGeometry {

    data class Mapping(
        val success: Boolean,
        val imageDisplacement: Int,
        val trackTravel: Float,
        val touchDistance: Float,
        val endX: Float,
        val clamped: Boolean,
        val error: String,
    ) {
        companion object {
            fun failure(error: String): Mapping =
                Mapping(false, 0, 0f, 0f, 0f, false, error)
        }
    }

    fun map(imageDisplacement: Int, trackStart: Float, trackEnd: Float): Mapping {
        if (imageDisplacement < 0 ||
            trackStart.isNaN() || trackStart.isInfinite() ||
            trackEnd.isNaN() || trackEnd.isInfinite() ||
            trackEnd <= trackStart
        ) {
            return Mapping.failure("invalid slider geometry")
        }
        val trackTravel = trackEnd - trackStart
        val touchDistance = minOf(trackTravel, imageDisplacement.toFloat())
        return Mapping(
            success = true,
            imageDisplacement = imageDisplacement,
            trackTravel = trackTravel,
            touchDistance = touchDistance,
            endX = trackStart + touchDistance,
            clamped = touchDistance < imageDisplacement,
            error = "",
        )
    }
}
