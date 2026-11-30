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
     * 范围 0~5000，用于放慢验证速度、降低风控概率。
     */
    @JvmStatic
    fun getCaptchaVerifyDelay(): Int {
        return try {
            (BaseModel.captchaVerifyDelay.value ?: 0).coerceIn(0, 5000)
        } catch (t: Throwable) {
            0
        }
    }
}
