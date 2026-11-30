package io.github.aoguai.sesameag.util

import io.github.aoguai.sesameag.model.BaseModel

/**
 * 全局功能开关。
 * 承载「自动验证(滑动和拼图)」开关与「验证延迟」配置，值随 config_v2.json 按账号保存。
 */
object FeatureFlagStore {

    @JvmStatic
    fun isSlideCaptchaEnabled(): Boolean {
        return try {
            BaseModel.autoSlideCaptchaEnabled.value == true
        } catch (t: Throwable) {
            true
        }
    }

    /**
     * 识别到需要验证后、真正执行滑动前的等待毫秒数。
     * 每次调用在 [最小值, 最大值] 区间内随机取一个值（0~10000），用于放慢并打乱验证节奏、降低风控概率。
     */
    @JvmStatic
    fun getCaptchaVerifyDelay(): Int {
        return try {
            var min = (BaseModel.captchaVerifyDelayMin.value ?: 1000).coerceIn(0, 10000)
            var max = (BaseModel.captchaVerifyDelayMax.value ?: 7000).coerceIn(0, 10000)
            if (min > max) {
                val t = min
                min = max
                max = t
            }
            RandomUtil.nextInt(min, max + 1)
        } catch (t: Throwable) {
            0
        }
    }
}
