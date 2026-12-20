package io.github.aoguai.sesameag.hook.captcha

import io.github.aoguai.sesameag.hook.ApplicationHook

/**
 * 目标应用版本画像（只保留验证码相关分段）。
 *
 * 分段依据 GR 的实测结论：
 * - ≤10.6.33：旧版手势验证；
 * - 10.7.16 ~ 10.7.76：模式 B（`n/m/v` + `r0`/`ThreadPoolFrame`）；
 * - 10.7.76 ~ 10.7.88：模式 A/B 都不可用，直接手势兜底；
 * - ≥10.7.90：模式 A（`u/t/C` + `k()`）。
 *
 * 版本读不到时归 UNKNOWN，运行时仍按视图能力探测，不依赖分段做唯一判断。
 */
internal object CaptchaVersionProfile {
    private const val TAG = "CaptchaVersionProfile"

    enum class Segment { LEGACY_GESTURE, UNKNOWN, MODE_B, AUTO_MISSING, MODE_A }

    val versionName: String
        get() = runCatching {
            val context = ApplicationHook.appContext ?: return ""
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        }.getOrDefault("")

    val segment: Segment
        get() {
            val version = parse(versionName)
            if (version[0] <= 0) return Segment.UNKNOWN
            if (compare(version, 10, 6, 33) <= 0) return Segment.LEGACY_GESTURE
            if (compare(version, 10, 7, 16) < 0) return Segment.UNKNOWN
            if (compare(version, 10, 7, 76) < 0) return Segment.MODE_B
            if (compare(version, 10, 7, 90) < 0) return Segment.AUTO_MISSING
            return Segment.MODE_A
        }

    /** 10.7.76 ~ 10.7.88：模式 A/B 都不可用，直接手势兜底。 */
    val isAutoCaptchaMissing: Boolean
        get() = segment == Segment.AUTO_MISSING

    fun describe(): String = "version=$versionName captcha=$segment"

    private fun parse(versionName: String): IntArray {
        val result = intArrayOf(0, 0, 0)
        if (versionName.isEmpty()) return result
        val parts = versionName.split(".")
        for (i in result.indices) {
            if (i >= parts.size) break
            result[i] = parts[i].takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
        return result
    }

    private fun compare(version: IntArray, a: Int, b: Int, c: Int): Int {
        val target = intArrayOf(a, b, c)
        for (i in version.indices) {
            if (version[i] != target[i]) return version[i].compareTo(target[i])
        }
        return 0
    }
}
