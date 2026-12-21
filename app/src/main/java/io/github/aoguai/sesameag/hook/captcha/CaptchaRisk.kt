package io.github.aoguai.sesameag.hook.captcha

import io.github.aoguai.sesameag.util.RiskReport

/**
 * 验证码类风控事件的统一上报口。
 *
 * 存在的理由：[RiskReport.report] 的 `module` / `item` 默认取任务上下文，
 * 而验证码全部发生在 hook 回调里、没有任务上下文，直接调用就会被写成 `<unknown>`，
 * 日志里既看不出是哪种验证，也分不清同一轮里的多次验证。
 * 这里把「验证类型」固定成枚举，保证每次命中都能解析出具体类型。
 */
object CaptchaRisk {

    /** 风控中心里统一的模块名，避免落到 `<unknown>`。 */
    private const val MODULE = "验证码"

    /**
     * 验证类型。新增验证方式时必须在这里加一项，不要传裸字符串。
     *
     * @param display 风控中心里显示的中文类型
     * @param rpc 日志行的 rpc 字段，保持英文便于检索
     */
    enum class Type(
        val display: String,
        val rpc: String,
    ) {
        H5_PUZZLE("h5拼图", "H5PuzzleCaptcha"),
        H5_PAGE("h5验证页", "H5CaptchaPage"),
        DIALOG_SLIDER("原生弹窗滑块", "CaptchaDialogSlider"),
        PAGE_SLIDER("原生页面滑动", "CaptchaPageSlider"),
        DIALOG_AUTO_SUBMIT("原生弹窗自动提交", "CaptchaDirectSubmit"),
    }

    /** 命中：确认出现验证，自动处理尚未结束。 */
    fun detected(
        type: Type,
        note: String? = null,
    ) = report(RiskReport.Result.DETECTED, type, note)

    /** 自动验证通过。必须来自身份明确的成功回执，不能用「窗口是否关闭」去猜。 */
    fun verified(
        type: Type,
        note: String? = null,
    ) = report(RiskReport.Result.AUTO_VERIFIED, type, note)

    /** 自动验证失败（已确认没有通过）。 */
    fun failed(
        type: Type,
        note: String? = null,
    ) = report(RiskReport.Result.VERIFY_FAILED, type, note)

    /** 无法自动处理，需要人工完成。 */
    fun manual(
        type: Type,
        note: String? = null,
    ) = report(RiskReport.Result.MANUAL_REQUIRED, type, note)

    private fun report(
        result: RiskReport.Result,
        type: Type,
        note: String?,
    ) {
        RiskReport.report(
            result = result,
            module = MODULE,
            rpc = type.rpc,
            item = type.display,
            note = note,
        )
    }
}
