package io.github.aoguai.sesameag.util

import io.github.aoguai.sesameag.model.BaseModel

/**
 * 全局功能开关。
 * 目前仅承载「自动验证(滑动和拼图)」开关，值随 config_v2.json 按账号保存。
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
}
