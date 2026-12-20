package io.github.aoguai.sesameag.hook.captcha

import io.github.aoguai.sesameag.model.BaseModel

/**
 * 自动验证功能的运行时开关，统一从模块配置读取，界面改动即时生效。
 *
 * 读不到配置（例如模块配置尚未初始化）时按默认开启处理，与 GR 的默认值一致。
 */
internal object CaptchaSettings {

    val autoSlideEnabled: Boolean
        // 模型字段的值是 Boolean?，必须用 getOrNull 兜底而不是 getOrDefault。
        get() = runCatching { BaseModel.autoSlideCaptchaEnabled.value }.getOrNull() ?: true
}
