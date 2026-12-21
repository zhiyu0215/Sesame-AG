package io.github.aoguai.sesameag.hook.captcha

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log as AndroidLog
import android.view.View
import io.github.aoguai.sesameag.hook.ApplicationHook
import io.github.aoguai.sesameag.hook.Toast
import io.github.aoguai.sesameag.util.Files
import io.github.aoguai.sesameag.util.Log
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 拼图验证处理（自动验证），7 个注入点：
 *
 * 1. `CaptchaDialog.show()`：识别“请进行验证”提示，弹窗显示后按能力驱动滑块
 *    （模式 A 字段直提 / 模式 B 原生 Runnable / 兜底手势），失败再转拼图手势方案；
 * 2. `CaptchaDialogUtil.a(Context, Map, View)`：替换为后台验证入口；
 * 3. `CaptchaManager.isNeedUseH5Captcha(Map)`：返回 false，强制原生分支；
 * 4. `CaptchaVerifyModule.onCaptchaVerify(Map, X)`：移除 type 参数；
 * 5. `CaptchaManager.waitPageResult()`：结果非 true 时执行解锁恢复；
 * 6. `RpcRdsUtilImpl.rdsCaptchaHandle(7 参数)`：结果 5/6 或异常时执行解锁恢复；
 * 7. `<前缀>.RdsHandler.openRdsCaptchaPage(Map, X, boolean)`：actionType 为重复验证、
 *    tips 为“请进行验证”且当前无前台 Activity 时，阻断页面并转后台处理。
 *
 * 类名按候选列表 + `CaptchaDialog` 包名前缀推导；视图字段 `e`、方法 `u/t/k/w/o` 与提示文案随版本变化，
 * 任一环节探测失败都保留原流程，绝不阻断用户手动验证。
 */
internal object PuzzleCaptchaHook {
    private const val TAG = "PuzzleCaptchaHook"

    internal val CAPTCHA_DIALOG_CLASSES = arrayOf(
        "com.alipay.rdssecuritysdk.v3.captcha.view.CaptchaDialog",
        "com.alipay.mobile.security.captcha.CaptchaDialog",
    )
    private val CAPTCHA_MANAGER_CLASSES = arrayOf(
        "com.alipay.apmobilesecuritysdk.captcha.CaptchaManager",
        "com.alipay.mobile.security.captcha.CaptchaManager",
        "com.alipay.rdssecuritysdk.v3.captcha.CaptchaManager",
    )
    private val VERIFY_MODULE_CLASSES = arrayOf(
        "com.alipay.blueshield.CaptchaVerifyModule",
        "com.alipay.mobile.security.captcha.CaptchaVerifyModule",
        "com.alipay.rdssecuritysdk.v3.captcha.CaptchaVerifyModule",
    )
    private val RPC_RDS_UTIL_CLASSES = arrayOf(
        "com.alipay.edge.observer.rpc.RpcRdsUtilImpl",
        "com.alipay.rdssecuritysdk.v3.captcha.RpcRdsUtilImpl",
    )
    private val DIALOG_UTIL_CLASSES = arrayOf(
        "com.alipay.rdssecuritysdk.v3.captcha.activity.CaptchaDialogUtil",
        "com.alipay.rdssecuritysdk.v3.captcha.CaptchaDialogUtil",
        "com.alipay.mobile.security.captcha.activity.CaptchaDialogUtil",
        "com.alipay.mobile.security.captcha.CaptchaDialogUtil",
    )
    private val RDS_HANDLER_CLASSES = arrayOf(
        "com.alipay.edge.observer.rpc.RdsHandler",
        "com.alipay.rdssecuritysdk.v3.captcha.RdsHandler",
        "com.alipay.mobile.security.captcha.RdsHandler",
    )

    /** 模式 B 的滑块 Runnable：mobilesecuritysdk 中固定的混淆类。 */
    internal val SLIDE_RUNNABLE_CLASSES = arrayOf(
        "com.alipay.android.phone.thirdparty.mobilesecuritysdk.obfuscated.r0",
    )

    /** 模式 B 的线程池：`ThreadPoolFrame.a()` 取单例，`g(Runnable)` 投递任务。 */
    internal val THREAD_POOL_FRAME_CLASSES = arrayOf(
        "com.alipay.apmobilesecuritysdk.tool.thread.ThreadPoolFrame",
    )

    /** 默认的异常提示关键词，命中后自动关闭提示栏。 */
    private val TIP_KEYWORDS = arrayOf("访问被拒绝", "人气太旺", "设置功能存在风险")

    /** 未知版本的兜底文案；实际字面量通过运行时学习得到。 */
    private const val TIP_VERIFY = "请进行验证"
    private const val TIPS_FILE_NAME = "captcha_tips.json"
    private const val PAGE_MANUAL_REPORT_INTERVAL_MS = 60_000L

    private val MAIN = Handler(Looper.getMainLooper())

    @Volatile private var installed = false
    @Volatile private var classLoaderRef: ClassLoader? = null
    @Volatile private var dialogUtilClass: Class<*>? = null
    @Volatile private var rdsHandlerClass: Class<*>? = null
    @Volatile private var captchaRootPackage: String? = null

    @Volatile private var verifyTips: String? = null
    @Volatile private var tipsLoaded = false
    @Volatile private var lastPageManualAt = 0L

    private val viewDumped = AtomicBoolean(false)
    private val showHandled = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())
    private val successReported = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())
    private val manualNeededReported = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())

    private val hooks = Collections.synchronizedList(ArrayList<XposedInterface.HookHandle>())

    // ------------------------------------------------------------------ 安装

    /** 宿主进程启动时调用一次；重复调用安全。 */
    fun install(classLoader: ClassLoader) {
        if (installed) return
        val xposed = xposedOrNull()
        if (xposed == null) {
            Log.error(TAG, "XposedInterface 未就绪，跳过自动验证安装")
            return
        }
        installed = true
        classLoaderRef = classLoader
        Log.i(TAG, "[CaptchaCompat] event=install_begin ${CaptchaVersionProfile.describe()}")

        hookClassGroup(candidates(CAPTCHA_DIALOG_CLASSES, "view.CaptchaDialog", "CaptchaDialog")) { clazz ->
            hookDialogShow(xposed, clazz)
        }
        hookDialogShowFallback(xposed)
        hookActivityDiagnostics(xposed)
        hookH5RiskUrl(xposed)
        hookClassGroup(candidates(CAPTCHA_MANAGER_CLASSES, "CaptchaManager")) { clazz ->
            hookCaptchaManager(xposed, clazz)
        }
        hookClassGroup(candidates(VERIFY_MODULE_CLASSES, "CaptchaVerifyModule")) { clazz ->
            hookVerifyModule(xposed, clazz)
        }
        hookClassGroup(candidates(RPC_RDS_UTIL_CLASSES, "RpcRdsUtilImpl")) { clazz ->
            hookRpcRdsUtil(xposed, clazz)
        }
        hookSubmitDiagnostics(xposed)

        dialogUtilClass = resolveFirst(candidates(DIALOG_UTIL_CLASSES, "CaptchaDialogUtil", "activity.CaptchaDialogUtil"))
        val utilClass = dialogUtilClass
        if (utilClass != null) {
            hookDialogUtil(xposed, utilClass)
        } else {
            Log.i(TAG, "未找到 CaptchaDialogUtil，后台验证入口跳过")
        }

        rdsHandlerClass = resolveRdsHandler()
        val handlerClass = rdsHandlerClass
        if (handlerClass != null) {
            hookOpenRdsCaptchaPage(xposed, handlerClass)
        } else {
            Log.i(TAG, "未解析到 RdsHandler，页面阻断跳过")
        }

        // 弹窗文案兜底关闭钩子（出现“需要验证/代理软件”类提示时自动关掉）。
        runCatching { CaptchaDialogHook.setup(classLoader) }
            .onFailure { Log.printStackTrace("$TAG#安装弹窗文案钩子失败", it) }

        // 启动后做一次 dry-run：只验证构造与字段，不触发验证、不回报结果；仅主进程执行。
        if (!isSubProcess()) {
            MAIN.postDelayed({ runCatching { dryRun() } }, 3000L)
        }
    }

    internal fun xposedOrNull(): XposedInterface? = runCatching { ApplicationHook.requireXposedInterface() }.getOrNull()

    internal fun classLoader(): ClassLoader? = classLoaderRef

    private fun isSubProcess(): Boolean = runCatching {
        io.github.aoguai.sesameag.hook.XposedEnv.processName.contains(":")
    }.getOrDefault(false)

    private fun hookClassGroup(classNames: Array<String>, action: (Class<*>) -> Unit) {
        for (className in classNames) {
            val clazz = findClassQuietly(className) ?: continue
            runCatching { action(clazz) }
                .onFailure { Log.printStackTrace("$TAG#处理目标类失败: $className", it) }
        }
    }

    /** 1. `CaptchaDialog.show()`：提示识别 + 显示后自动提交。 */
    private fun hookDialogShow(xposed: XposedInterface, clazz: Class<*>) {
        val show = runCatching { clazz.getDeclaredMethod("show") }.getOrNull()
        if (show == null) {
            Log.error(TAG, "未找到 show 方法，跳过: ${clazz.name}")
            return
        }
        installHook(xposed, show) { chain ->
            val dialog = chain.thisObject
            if (CaptchaSettings.autoSlideEnabled) {
                val map = readMapField(dialog)
                val tips = if (map == null) null else asString(map["tips"])
                if (map != null && isVerifyTips(tips)) {
                    if (readViewField(dialog) != null) {
                        learnVerifyTips(tips)
                        Log.i(TAG, "检测到验证提示，模式A准备字段直提: $tips")
                    }
                }
            }
            val result = chain.proceed()
            runCatching { handleDialogShown(dialog) }
                .onFailure { Log.printStackTrace("$TAG#处理验证弹窗失败", it) }
            result
        }
        hookValidateResult(xposed, clazz)
        Log.i(TAG, "CaptchaDialog.show 已挂载: ${clazz.name}")
    }

    /** 弹窗显示后的统一处理：模式 A → 拼图手势 → 提示手动。 */
    private fun handleDialogShown(dialog: Any?) {
        if (dialog == null) return
        if (showHandled.put(dialog, true) != null) return
        if (!CaptchaSettings.autoSlideEnabled) {
            Log.i(TAG, "滑动验证开关未开启，跳过: ${dialog.javaClass.name}")
            return
        }
        val map = readMapField(dialog)
        val view = readViewField(dialog)
        val tips = if (map == null) null else asString(map["tips"])
        val mode = CaptchaDirectDriver.detectSliderMode(view)
        Log.i(
            TAG,
            "弹窗show: ${dialog.javaClass.name} map=${map?.keys ?: "null"} " +
                "view=${view?.javaClass?.name ?: "null"} tips=$tips 模式=$mode",
        )
        if (map == null && view == null) return
        // 命中：先落一条「已命中」，保证风控中心不会因为后面某条自动方案没走通而漏记。
        CaptchaRisk.detected(
            CaptchaRisk.Type.DIALOG_SLIDER,
            "弹窗 ${dialog.javaClass.simpleName} tips=$tips view=${view?.javaClass?.simpleName ?: "null"}",
        )
        if (view != null && viewDumped.compareAndSet(false, true)) dumpStructure(view.javaClass)

        if (handleDialogShownLegacy(dialog, tips, view)) return
        if (!armPuzzle(dialog, view, tips)) {
            if (map != null) handleTips(dialog, map, view) else reportManualNeeded(dialog, tips)
        }
    }

    /** 模式 A/手势驱动；返回 true 表示已接管。 */
    private fun handleDialogShownLegacy(dialog: Any, tips: String?, view: View?): Boolean {
        if (view == null) return false
        if (CaptchaVersionProfile.isAutoCaptchaMissing) {
            Log.i(TAG, "当前版本 ${CaptchaVersionProfile.versionName} 无自动验证模式，直接手势兜底")
            return CaptchaDirectDriver.driveSlider(view).also {
                Log.i(TAG, "手势兜底: ${if (it) "已触发" else "失败"}")
            }
        }
        if (isVerifyTips(tips) || CaptchaDirectDriver.detectSliderMode(view) != CaptchaDirectDriver.SliderMode.UNKNOWN) {
            // 提示文案变化时，只要视图结构可识别（u/t/C 或 n/m/v）同样自动提交。
            return CaptchaDirectDriver.scheduleDirectSubmit(dialog, view)
        }
        return false
    }

    /** 拼图手势方案：验证内容确实在 WebView 里才接管，失败回调里提示手动完成。 */
    fun armPuzzle(dialog: Any?, view: View?, tips: String?): Boolean {
        if (dialog is Dialog && view != null && CaptchaPuzzleSolver.containsWebView(view)) {
            return CaptchaPuzzleSolver.arm("验证弹窗", dialog, { reportManualNeeded(dialog, tips) }, 15)
        }
        return false
    }

    /** 诊断用：记录前台 Activity，并在 XRiver/Nebula/H5 页面启动自动验证。 */
    private fun hookActivityDiagnostics(xposed: XposedInterface) {
        val onResume = runCatching {
            Activity::class.java.getDeclaredMethod("onResume")
        }.getOrNull() ?: return
        installHook(xposed, onResume) { chain ->
            val result = chain.proceed()
            val activity = chain.thisObject
            if (activity is Activity && CaptchaSettings.autoSlideEnabled) {
                CaptchaWindows.updateTop(activity)
                val lower = activity.javaClass.name.lowercase(Locale.ROOT)
                if (lower.contains("xriver") || lower.contains("nebula") || lower.contains("h5activity")) {
                    runCatching { armPuzzleForPage(activity) }
                        .onFailure { Log.printStackTrace("$TAG#页面自动验证失败", it) }
                }
            }
            result
        }
        Log.i(TAG, "Activity.onResume 诊断钩子已挂载")
    }

    /**
     * XRiver/Nebula 页面：先静默扫描，识别到 H5 拼图后按拼图方案自动过验证；
     * 拼图失败时再跑页面级滑动处理器。
     */
    private fun armPuzzleForPage(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        // armPassive 要的是 () -> Unit，不是 Runnable。
        CaptchaPuzzleSolver.armPassive("XRiver页面") {
            val handled = runCatching { CaptchaPageHandler.handleActivity(activity) }.getOrDefault(false)
            Log.i(TAG, "本地滑动验证(页面): ${if (handled) "已触发" else "未发现滑动验证"}")
            if (!handled && CaptchaPuzzleSolver.sawPuzzle()) reportManualForPage()
        }
        if (decor.width <= 0 && decor.height <= 0) {
            Log.i(TAG, "XRiver 页面尚未布局，交由被动扫描处理")
        }
    }

    /** H5 风险页 URL 关键词，命中即启动拼图自动验证。 */
    private val H5_RISK_KEYWORDS = arrayOf(
        "captcha", "180020010001270421", "x-dispose-trace",
        "disposeapplication", "disposedname", "disposename",
    )

    /** 支付宝 H5 可能用自带 WebView 渲染，两个类都尝试挂钩。 */
    private val WEBVIEW_CLASSES = arrayOf(
        "android.webkit.WebView", "com.alipay.mywebview.sdk.WebView",
    )

    @Volatile private var lastH5RiskUrl: String? = null
    @Volatile private var lastH5ArmAt = 0L

    /** H5 验证页触发：`WebView.loadUrl` URL 命中验证/处置页关键词时启动自动验证。 */
    private fun hookH5RiskUrl(xposed: XposedInterface) {
        for (className in WEBVIEW_CLASSES) {
            val clazz = findClassQuietly(className) ?: continue
            val one = runCatching { clazz.getDeclaredMethod("loadUrl", String::class.java) }.getOrNull()
            if (one != null) {
                installHook(xposed, one) { chain ->
                    if (CaptchaSettings.autoSlideEnabled && chain.args.isNotEmpty()) {
                        inspectRiskUrl(chain.args[0])
                    }
                    chain.proceed()
                }
            }
            val two = runCatching {
                clazz.getDeclaredMethod("loadUrl", String::class.java, Map::class.java)
            }.getOrNull()
            if (two != null) {
                installHook(xposed, two) { chain ->
                    if (CaptchaSettings.autoSlideEnabled && chain.args.isNotEmpty()) {
                        inspectRiskUrl(chain.args[0])
                    }
                    chain.proceed()
                }
            }
            if (one != null || two != null) Log.i(TAG, "WebView.loadUrl Hook 已挂载: $className")
        }
    }

    private fun inspectRiskUrl(value: Any?) {
        val url = value as? String ?: return
        val lower = url.lowercase(Locale.ROOT)
        for (keyword in H5_RISK_KEYWORDS) {
            if (!lower.contains(keyword)) continue
            val now = android.os.SystemClock.uptimeMillis()
            if (url == lastH5RiskUrl && now - lastH5ArmAt < 10_000L) return
            lastH5RiskUrl = url
            lastH5ArmAt = now
            Log.i(TAG, "H5 风险页命中($keyword)，启动拼图自动验证: ${shorten(url)}")
            CaptchaPuzzleSolver.arm("H5风险页")
            return
        }
    }

    private fun shorten(url: String): String =
        if (url.length <= 160) url else url.substring(0, 160) + "..."

    /** 兜底：候选列表未覆盖的验证弹窗（类名含 captcha/verify）也走同一处理逻辑。 */
    private fun hookDialogShowFallback(xposed: XposedInterface) {
        val show = runCatching { Dialog::class.java.getDeclaredMethod("show") }.getOrNull()
        if (show != null) {
            installHook(xposed, show) { chain ->
                val result = chain.proceed()
                runCatching { dispatchFallbackDialog(chain.thisObject) }
                result
            }
        }
        // show() 被子类重写且不回调 super 时不会触发；onStart 由所有弹窗显示时统一调用。
        val onStart = runCatching { Dialog::class.java.getDeclaredMethod("onStart") }.getOrNull()
        if (onStart != null) {
            installHook(xposed, onStart) { chain ->
                val result = chain.proceed()
                runCatching { dispatchFallbackDialog(chain.thisObject) }
                result
            }
        }
        Log.i(TAG, "兜底 Dialog.show/onStart Hook 已挂载")
    }

    private fun dispatchFallbackDialog(dialog: Any?) {
        if (dialog == null || !CaptchaSettings.autoSlideEnabled) return
        val clazz = dialog.javaClass
        if (!isKnownCaptchaDialog(clazz)) {
            val name = clazz.name.lowercase(Locale.ROOT)
            if (!name.contains("captcha") && !name.contains("verify")) return
        }
        handleDialogShown(dialog)
    }

    private fun isKnownCaptchaDialog(clazz: Class<*>): Boolean =
        CAPTCHA_DIALOG_CLASSES.any { it == clazz.name }

    /** `CaptchaDialog.b(ValidateResult)`：记录真实验证结果，可判定时同时提示。 */
    private fun hookValidateResult(xposed: XposedInterface, clazz: Class<*>) {
        var count = 0
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java && count == 0) {
            for (method in current.declaredMethods) {
                val parameters = method.parameterTypes
                if (method.name != "b" || parameters.size != 1) continue
                if (parameters[0].simpleName != "ValidateResult") continue
                installHook(xposed, method) { chain ->
                    val result = chain.proceed()
                    if (CaptchaSettings.autoSlideEnabled) {
                        val value = chain.args.getOrNull(0)
                        val success = parseValidateSuccess(value)
                        val detail = describeValidateResult(value) +
                            (success?.let { if (it) " => 成功" else " => 失败" } ?: "")
                        Log.i(TAG, "CaptchaDialog.b(ValidateResult): $detail")
                        if (success != null) notifyValidateResult(chain.thisObject, success)
                    }
                    result
                }
                count++
            }
            current = current.superclass
        }
        Log.i(TAG, "CaptchaDialog.b(ValidateResult) Hook 数量: $count")
    }

    /** 只读诊断：记录真实提交前的字段与提交请求体，不修改任何参数。 */
    private fun hookSubmitDiagnostics(xposed: XposedInterface) {
        val dialogClass = findClassQuietly(CAPTCHA_DIALOG_CLASSES[0])
        if (dialogClass != null) {
            for (method in dialogClass.declaredMethods) {
                if (method.name != "c" || method.parameterTypes.size != 6) continue
                installHook(xposed, method) { chain ->
                    val result = chain.proceed()
                    if (CaptchaSettings.autoSlideEnabled) {
                        val args = chain.args
                        Log.i(
                            TAG,
                            "提交请求: encryptVersion=${args.getOrNull(1)}，" +
                                "encryptData长度=${lengthOf(args.getOrNull(0))}，" +
                                "extra长度=${lengthOf(args.getOrNull(2))}，B=${args.getOrNull(3)}，" +
                                "elapsed=${args.getOrNull(4)}，C=${args.getOrNull(5)}",
                        )
                    }
                    result
                }
            }
        }
        val barClass = resolveFirst(candidates(arrayOf("com.alipay.rdssecuritysdk.v3.captcha.view.CaptchaProcessBar"), "view.CaptchaProcessBar"))
            ?: return
        for (method in barClass.declaredMethods) {
            if (method.name != "k" || method.parameterTypes.isNotEmpty()) continue
            installHook(xposed, method) { chain ->
                val bar = chain.thisObject
                if (CaptchaSettings.autoSlideEnabled && bar != null) {
                    Log.i(
                        TAG,
                        "提交前参数: u=${CaptchaReflect.readField(bar, "u")}，t=${CaptchaReflect.readField(bar, "t")}，" +
                            "B=${CaptchaReflect.readField(bar, "B")}，C=${CaptchaReflect.readField(bar, "C")}，" +
                            "回调非空=${CaptchaReflect.readField(bar, "w") != null}，" +
                            "RDSClient非空=${CaptchaReflect.readField(bar, "x") != null}",
                    )
                }
                chain.proceed()
            }
        }
    }

    private fun lengthOf(value: Any?): Int = if (value is String) value.length else -1

    /** 汇总 ValidateResult 的简单字段，用于观察真实返回结构。 */
    private fun describeValidateResult(result: Any?): String {
        if (result == null) return "null"
        val builder = StringBuilder(result.javaClass.simpleName)
        var current: Class<*>? = result.javaClass
        var printed = 0
        while (current != null && current != Any::class.java && printed < 8) {
            for (field in current.declaredFields) {
                if (printed >= 8) break
                if (Modifier.isStatic(field.modifiers)) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(result)
                }.getOrNull() ?: continue
                if (value is Map<*, *> || value is Collection<*>) continue
                builder.append(", ").append(field.name).append('=').append(value)
                printed++
            }
            current = current.superclass
        }
        return builder.toString()
    }

    /** 尽力从 ValidateResult 中取成功标志；结构未知时返回 null。 */
    private fun parseValidateSuccess(result: Any?): Boolean? {
        if (result == null) return null
        var current: Class<*>? = result.javaClass
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (field.type != Boolean::class.javaPrimitiveType && field.type != java.lang.Boolean::class.java) continue
                val name = field.name.lowercase(Locale.ROOT)
                if (!name.contains("success") && !name.contains("valid") && name != "pass") continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(result)
                }.getOrNull()
                if (value is Boolean) return value
            }
            current = current.superclass
        }
        return null
    }

    /** 2. `CaptchaDialogUtil.a(Context, Map, View)`：替换为后台验证。 */
    private fun hookDialogUtil(xposed: XposedInterface, clazz: Class<*>) {
        var count = 0
        for (method in clazz.declaredMethods) {
            val parameters = method.parameterTypes
            if (method.name != "a" || parameters.size != 3) continue
            if (!Map::class.java.isAssignableFrom(parameters[1])) continue
            installHook(xposed, method) { chain ->
                if (!CaptchaSettings.autoSlideEnabled) {
                    chain.proceed()
                } else {
                    val map = chain.args.getOrNull(1) as? Map<*, *>
                    if (Modifier.isAbstract(clazz.modifiers)) {
                        Log.i(TAG, "CaptchaDialogUtil 为抽象类，跳过构造式后台验证（keys=${map?.keys}）")
                        chain.proceed()
                    } else {
                        val context = chain.args.getOrNull(0) as? Context ?: ApplicationHook.appContext
                        if (context == null || map == null) {
                            chain.proceed()
                        } else {
                            val ok = runBackgroundVerification(context, map, chain.args.getOrNull(2), null)
                            if (!ok) {
                                // 后台验证不可用时放行原流程：弹窗里的自动滑动会继续处理。
                                Log.error(TAG, "后台验证不可用，保留原验证流程，交由弹窗内自动滑动")
                                chain.proceed()
                            } else {
                                // 替换语义：后台流程已启动，不再执行原弹窗流程。
                                Log.i(TAG, "自动验证已触发，等待验证结果")
                                Toast.show("自动验证已触发", true)
                                null
                            }
                        }
                    }
                }
            }
            count++
        }
        Log.i(TAG, "CaptchaDialogUtil.a Hook 数量: $count，类: ${clazz.name}")
    }

    /** 3/5. `CaptchaManager`：H5 分支与 waitPageResult 恢复。 */
    private fun hookCaptchaManager(xposed: XposedInterface, clazz: Class<*>) {
        var h5 = 0
        var wait = 0
        for (method in clazz.declaredMethods) {
            val parameters = method.parameterTypes
            if (method.name == "isNeedUseH5Captcha" && parameters.size == 1 &&
                Map::class.java.isAssignableFrom(parameters[0])
            ) {
                installHook(xposed, method) { chain ->
                    if (CaptchaSettings.autoSlideEnabled) {
                        Log.i(TAG, "isNeedUseH5Captcha 强制 false")
                        false
                    } else {
                        chain.proceed()
                    }
                }
                h5++
            } else if (method.name == "waitPageResult" && parameters.isEmpty()) {
                installHook(xposed, method) { chain ->
                    val result = chain.proceed()
                    if (CaptchaSettings.autoSlideEnabled && result != true) {
                        Log.i(TAG, "waitPageResult 未成功，执行解锁恢复")
                        recoverCaptchaState()
                    }
                    result
                }
                wait++
            }
        }
        Log.i(TAG, "CaptchaManager Hook: H5=$h5, waitPageResult=$wait，类: ${clazz.name}")
    }

    /** 4. `CaptchaVerifyModule.onCaptchaVerify(Map, X)`：移除 type。 */
    private fun hookVerifyModule(xposed: XposedInterface, clazz: Class<*>) {
        var count = 0
        for (method in clazz.declaredMethods) {
            val parameters = method.parameterTypes
            if (method.name != "onCaptchaVerify" || parameters.size != 2) continue
            if (!Map::class.java.isAssignableFrom(parameters[0])) continue
            installHook(xposed, method) { chain ->
                if (CaptchaSettings.autoSlideEnabled) {
                    @Suppress("UNCHECKED_CAST")
                    val map = chain.args.getOrNull(0) as? MutableMap<Any?, Any?>
                    if (map != null) {
                        runCatching {
                            val type = map.remove("type")
                            Log.i(TAG, "onCaptchaVerify 命中，移除 type=$type，keys=${map.keys}")
                        }.onFailure { Log.printStackTrace("$TAG#onCaptchaVerify 移除 type 失败", it) }
                    }
                }
                chain.proceed()
            }
            count++
        }
        Log.i(TAG, "onCaptchaVerify Hook 数量: $count，类: ${clazz.name}")
    }

    /** 6. `RpcRdsUtilImpl.rdsCaptchaHandle(7 参数)`：失败码恢复。 */
    private fun hookRpcRdsUtil(xposed: XposedInterface, clazz: Class<*>) {
        var count = 0
        for (method in clazz.declaredMethods) {
            if (method.name != "rdsCaptchaHandle" || method.parameterTypes.size != 7) continue
            installHook(xposed, method) { chain ->
                val result = chain.proceed()
                if (CaptchaSettings.autoSlideEnabled) {
                    val code = (result as? Number)?.toInt() ?: -1
                    if (code == 5 || code == 6) {
                        Log.i(TAG, "rdsCaptchaHandle 返回 $code，执行解锁恢复")
                        recoverCaptchaState()
                    }
                }
                result
            }
            count++
        }
        Log.i(TAG, "rdsCaptchaHandle Hook 数量: $count，类: ${clazz.name}")
    }

    /** 7. `RdsHandler.openRdsCaptchaPage(Map, X, boolean)`：重复验证转后台。 */
    private fun hookOpenRdsCaptchaPage(xposed: XposedInterface, clazz: Class<*>) {
        var count = 0
        for (method in clazz.declaredMethods) {
            val parameters = method.parameterTypes
            if (method.name != "openRdsCaptchaPage" || parameters.size != 3) continue
            if (!Map::class.java.isAssignableFrom(parameters[0])) continue
            installHook(xposed, method) { chain ->
                var replaced = false
                if (CaptchaSettings.autoSlideEnabled) {
                    val map = chain.args.getOrNull(0) as? Map<*, *>
                    if (map != null) {
                        if (!isBackgroundCaptcha(map)) {
                            // 普通验证页保留原流程，不能提前回报失败。
                            Log.i(TAG, "非重复验证页，保留原流程")
                        } else if (hasForegroundActivity()) {
                            // 前台存在 Activity 时保留原验证页，由 CaptchaDialog#show 内的自动滑动处理。
                            Log.i(TAG, "前台存在 Activity，保留原验证页面，交由弹窗内自动滑动")
                        } else if (!hasUsableCreation(dialogUtilClass)) {
                            Log.i(TAG, "CaptchaDialogUtil 无可构造方式，保留原验证页面")
                        } else {
                            Log.i(TAG, "openRdsCaptchaPage 命中后台验证条件，转后台处理")
                            replaced = true
                            MAIN.post {
                                val ok = runBackgroundVerification(
                                    ApplicationHook.appContext,
                                    map,
                                    chain.args.getOrNull(1),
                                ) { success ->
                                    notifyPageResult(success)
                                    showResultToast(success, CaptchaRisk.Type.H5_PAGE)
                                }
                                if (!ok) {
                                    notifyPageResult(false)
                                    showResultToast(false, CaptchaRisk.Type.H5_PAGE)
                                }
                            }
                        }
                    }
                }
                if (replaced) null else chain.proceed()
            }
            count++
        }
        Log.i(TAG, "openRdsCaptchaPage Hook 数量: $count，类: ${clazz.name}")
    }

    // ------------------------------------------------------------------ 后台验证

    /**
     * 后台验证主流程：
     * 反射构造 `CaptchaDialogUtil` → 设置 Map 与回调 → 读取视图 → 触发 `k()`。
     */
    private fun runBackgroundVerification(
        context: Context?,
        map: Map<*, *>,
        extra: Any?,
        callback: ((Boolean) -> Unit)?,
    ): Boolean {
        if (context == null) return false
        val utilClass = dialogUtilClass
            ?: resolveFirst(candidates(DIALOG_UTIL_CLASSES, "CaptchaDialogUtil", "activity.CaptchaDialogUtil"))
            ?: run {
                Log.error(TAG, "CaptchaDialogUtil 不可用，保留原流程")
                return false
            }
        return try {
            val util = createDialogUtil(utilClass, context)
            CaptchaReflect.call(util, "u", map)
            if (extra != null) CaptchaReflect.call(util, "t", extra)

            val view = readViewField(util)
            if (view == null) {
                Log.i(TAG, "CaptchaDialogUtil 视图字段 e 不存在，保留原流程")
                return false
            }
            if (!handleTips(util, map, view)) return false

            Log.i(TAG, "自动验证: 触发方法${map["operationType"]}")
            if (!CaptchaDirectDriver.driveSlider(view)) {
                // 当前结构无法自动驱动：返回 false，调用方会保留原弹窗供手动验证。
                Log.i(TAG, "后台自动验证未触发，保留原验证流程")
                return false
            }
            MAIN.postDelayed({
                if (callback == null) {
                    CaptchaReflect.writeField(view, "l", true)
                    CaptchaReflect.call(view, "__onDetachedFromWindow_stub_private")
                } else {
                    runCatching {
                        callback(true)
                        CaptchaReflect.call(util, "w")
                        CaptchaReflect.call(util, "o")
                    }.onFailure { callback(false) }
                }
            }, 2500L)
            true
        } catch (t: Throwable) {
            Log.printStackTrace("$TAG#后台验证失败", t)
            false
        }
    }

    /**
     * 提示语判定：
     * - “请进行验证”且视图可见：只做学习，继续自动验证；
     * - 视图结构不匹配：保留弹窗并提示手动完成（不能关掉提示栏，否则弹窗会被 dismiss）；
     * - 命中异常关键词：自动关闭提示栏。
     */
    private fun handleTips(target: Any, map: Map<*, *>, view: View?): Boolean {
        val tips = asString(map["tips"])
        if (isVerifyTips(tips)) {
            if (view != null && view.visibility == View.VISIBLE) {
                learnVerifyTips(tips)
                return true
            }
            reportManualNeeded(target, tips)
            return false
        }
        if (tips != null) {
            for (keyword in TIP_KEYWORDS) {
                if (tips.contains(keyword)) {
                    Log.error(TAG, "自动关闭异常提示栏: $tips 触发方法${map["operationType"]}")
                    closeTipBar(target)
                    return false
                }
            }
        }
        return false
    }

    /** 页面路径（XRiver/H5）自动验证失败：提示手动，并只记一条失败。 */
    private fun reportManualForPage() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastPageManualAt < PAGE_MANUAL_REPORT_INTERVAL_MS) return
        lastPageManualAt = now
        Log.record("拼图验证❌失败（页面拼图与本地滑动都未通过），请手动完成验证")
        Log.error("拼图验证❌失败（页面拼图与本地滑动都未通过），请手动完成验证")
        CaptchaRisk.manual(CaptchaRisk.Type.H5_PAGE, "页面拼图与本地滑动都未通过")
        Toast.show("自动验证未通过，请手动完成", true)
    }

    fun reportManualNeeded(target: Any?, tips: String?) {
        if (target == null) return
        if (manualNeededReported.put(target, true) != null) return
        Log.i(TAG, "自动验证不支持当前弹窗结构，保留弹窗等待手动验证: $tips")
        Log.record("拼图验证⚠️ 无自动验证能力，需手动完成")
        CaptchaRisk.manual(CaptchaRisk.Type.DIALOG_SLIDER, tips ?: "不支持的弹窗结构")
        Toast.show("自动验证不支持此验证类型，请手动完成", true)
    }

    private fun closeTipBar(target: Any) {
        CaptchaReflect.call(target, "__onDetachedFromWindow_stub_private")
        MAIN.postDelayed({ dismissQuietly(target) }, 10L)
    }

    private fun notifyValidateResult(dialog: Any?, success: Boolean) {
        if (success && dialog != null && successReported.put(dialog, true) != null) {
            Log.i(TAG, "该弹窗已提示过验证成功，忽略重复回执")
            return
        }
        showResultToast(success, CaptchaRisk.Type.DIALOG_SLIDER)
    }

    /** 验证结果统一日志 + Toast 提示；同时把权威回执写进风控中心。 */
    private fun showResultToast(
        success: Boolean,
        type: CaptchaRisk.Type,
    ) {
        val message = if (success) "自动验证完成" else "自动验证失败，请手动完成"
        Log.i(TAG, message)
        Log.record("拼图验证${if (success) "✅成功" else "❌失败"}")
        // 这里是宿主自己的验证回执，是唯一可信的结果来源。
        // 之前按「窗口是否关闭」去猜，出现过日志写失败、实际已经通过的情况。
        if (success) {
            CaptchaRisk.verified(type, "宿主验证回执成功")
        } else {
            CaptchaRisk.failed(type, "宿主验证回执失败")
        }
        Toast.show(message, true)
    }

    /** 恢复动作：解除验证页与 RPC 拦截状态。 */
    private fun recoverCaptchaState() {
        val manager = captchaManagerInstance() ?: return
        CaptchaReflect.call(manager, "unLockIsCaptchaPageOn")
        CaptchaReflect.call(manager, "unLockIsRpcInterceptOn")
    }

    /** 向 CaptchaManager 回报页面结果。 */
    private fun notifyPageResult(success: Boolean) {
        val manager = captchaManagerInstance() ?: return
        runCatching {
            CaptchaReflect.call(manager, "notifyPageResult", success)
            if (success) CaptchaReflect.call(manager, "unLockIsCaptchaPageOn")
        }.onFailure { Log.printStackTrace("$TAG#notifyPageResult 调用失败", it) }
    }

    private fun captchaManagerInstance(): Any? {
        for (className in candidates(CAPTCHA_MANAGER_CLASSES, "CaptchaManager")) {
            val clazz = findClassQuietly(className) ?: continue
            val instance = runCatching { CaptchaReflect.callStatic(clazz, "getInstance") }.getOrNull()
            if (instance != null) return instance
        }
        return null
    }

    private fun isBackgroundCaptcha(map: Map<*, *>): Boolean {
        val actionType = asString(map["actionType"])
        val tips = asString(map["tips"])
        val repeat = actionType == "captcha_repeat" || actionType == "captcha_no_repeat"
        if (repeat && tips != null) learnVerifyTips(tips)
        return repeat && isVerifyTips(tips)
    }

    // ------------------------------------------------------------------ 文案学习

    private val tipsFile: java.io.File by lazy { Files.child(Files.CONFIG_DIR, TIPS_FILE_NAME) }

    /**
     * 动态还原 tips 字面量：验证文案随版本变化且可能被混淆，
     * 这里从宿主真实验证页学习文案并持久化到模块私有存储。
     */
    private fun isVerifyTips(tips: String?): Boolean {
        if (tips.isNullOrEmpty()) return false
        val learned = learnedVerifyTips()
        if (!learned.isNullOrEmpty() && (learned == tips || tips.contains(learned))) return true
        // 学习值未命中时按“包含验证”判断，兼容文案变更并触发重新学习。
        return tips.contains(TIP_VERIFY) || tips.contains("验证")
    }

    private fun learnVerifyTips(tips: String?) {
        if (tips.isNullOrEmpty() || !tips.contains("验证")) return
        if (tips == learnedVerifyTips()) return
        verifyTips = tips
        runCatching {
            val json = JSONObject().put("verify_tips", tips)
            Files.writeAtomically(json.toString(), tipsFile)
        }.onFailure { Log.printStackTrace("$TAG#保存验证文案失败", it) }
        Log.i(TAG, "动态学习验证提示文案: $tips")
    }

    private fun learnedVerifyTips(): String? {
        if (!tipsLoaded) {
            synchronized(this) {
                if (!tipsLoaded) {
                    verifyTips = runCatching {
                        JSONObject(Files.readText(tipsFile)).optString("verify_tips").ifEmpty { null }
                    }.getOrNull()
                    tipsLoaded = true
                }
            }
        }
        return verifyTips
    }

    // ------------------------------------------------------------------ 前台判定

    private fun hasForegroundActivity(): Boolean {
        val activity = CaptchaWindows.topActivity() ?: return false
        return !activity.isFinishing && !activity.isDestroyed
    }

    private fun dismissQuietly(target: Any?) {
        if (target == null) return
        runCatching {
            if (target is Dialog) target.dismiss() else CaptchaReflect.call(target, "dismiss")
        }
    }

    // ------------------------------------------------------------------ 反射工具

    private fun asString(value: Any?): String? = value?.toString()

    private fun resolveFirst(classNames: Array<String>): Class<*>? {
        for (className in classNames) findClassQuietly(className)?.let { return it }
        return null
    }

    /** 按包名前缀从 CaptchaDialog 推导 RdsHandler。 */
    private fun resolveRdsHandler(): Class<*>? =
        resolveFirst(candidates(RDS_HANDLER_CLASSES, "RdsHandler"))

    /**
     * 以已定位的 CaptchaDialog 为锚点推导同族类名：
     * 用包前缀 + 类是否存在探测，结果放在候选数组之前，找不到时仍回退到硬编码候选。
     */
    private fun candidates(base: Array<String>, vararg relativeNames: String): Array<String> {
        val root = captchaRootPackage() ?: return base
        val result = LinkedHashSet<String>()
        for (relative in relativeNames) {
            val className = "$root.$relative"
            if (findClassQuietly(className) != null) result.add(className)
        }
        result.addAll(base)
        return result.toTypedArray()
    }

    private fun captchaRootPackage(): String? {
        captchaRootPackage?.let { return it }
        val dialogClass = resolveFirst(CAPTCHA_DIALOG_CLASSES) ?: return null
        val name = dialogClass.name
        val index = name.lastIndexOf('.')
        if (index <= 0) return null
        var pkg = name.substring(0, index)
        if (pkg.endsWith(".view")) pkg = pkg.dropLast(".view".length)
        captchaRootPackage = pkg
        Log.i(TAG, "验证类包前缀: $pkg")
        return pkg
    }

    private fun findClassQuietly(className: String?): Class<*>? {
        if (className.isNullOrEmpty()) return null
        val loader = classLoaderRef ?: return null
        return CaptchaReflect.classByName(loader, className)
    }

    private fun readMapField(target: Any?): Map<*, *>? {
        if (target == null) return null
        val value = CaptchaReflect.readField(target, "k")
        if (value is Map<*, *>) return value
        var current: Class<*>? = target.javaClass
        while (current != null) {
            for (field in current.declaredFields) {
                if (!Map::class.java.isAssignableFrom(field.type)) continue
                val fieldValue = runCatching {
                    field.isAccessible = true
                    field.get(target)
                }.getOrNull()
                if (fieldValue is Map<*, *>) return fieldValue
            }
            current = current.superclass
        }
        return null
    }

    private fun readViewField(target: Any?): View? {
        if (target == null) return null
        val value = CaptchaReflect.readField(target, "e")
        if (value is View) return value
        var current: Class<*>? = target.javaClass
        while (current != null) {
            for (field in current.declaredFields) {
                if (!View::class.java.isAssignableFrom(field.type)) continue
                val fieldValue = runCatching {
                    field.isAccessible = true
                    field.get(target)
                }.getOrNull()
                if (fieldValue is View) return fieldValue
            }
            current = current.superclass
        }
        return null
    }

    /** 动态构造 `CaptchaDialogUtil`：按 (Context...) → 无参 → 静态工厂 的顺序尝试。 */
    private fun createDialogUtil(utilClass: Class<*>, context: Context): Any {
        var last: Throwable? = null
        val contextCandidates = arrayOf<Any?>(context, CaptchaWindows.topActivity())
        for (constructor in utilClass.declaredConstructors) {
            val types = constructor.parameterTypes
            if (types.isEmpty()) continue
            val firstArg = matchContextArg(types[0], contextCandidates) ?: continue
            val args = arrayOfNulls<Any?>(types.size)
            args[0] = firstArg
            for (i in 1 until types.size) args[i] = defaultValue(types[i])
            runCatching {
                constructor.isAccessible = true
                return constructor.newInstance(*args)!!
            }.onFailure { last = it }
        }
        for (constructor in utilClass.declaredConstructors) {
            if (constructor.parameterTypes.isNotEmpty()) continue
            runCatching {
                constructor.isAccessible = true
                return constructor.newInstance()!!
            }.onFailure { last = it }
        }
        for (method in utilClass.declaredMethods) {
            if (!Modifier.isStatic(method.modifiers)) continue
            if (!utilClass.isAssignableFrom(method.returnType)) continue
            val types = method.parameterTypes
            runCatching {
                method.isAccessible = true
                when (types.size) {
                    0 -> return method.invoke(null)!!
                    1 -> {
                        val firstArg = matchContextArg(types[0], contextCandidates)
                        if (firstArg != null) return method.invoke(null, firstArg)!!
                    }
                }
            }.onFailure { last = it }
        }
        logConstructors(utilClass)
        throw last ?: NoSuchMethodException("${utilClass.name} 无可用的构造器或静态工厂")
    }

    /** 预判是否存在可满足的构造方式，避免先阻断页面再失败。 */
    private fun hasUsableCreation(utilClass: Class<*>?): Boolean {
        utilClass ?: return false
        if (utilClass.declaredConstructors.any { it.parameterTypes.isEmpty() }) return true
        val contextCandidates = arrayOf<Any?>(ApplicationHook.appContext, CaptchaWindows.topActivity())
        if (utilClass.declaredConstructors.any {
                it.parameterTypes.isNotEmpty() && matchContextArg(it.parameterTypes[0], contextCandidates) != null
            }
        ) {
            return true
        }
        return utilClass.declaredMethods.any { method ->
            if (!Modifier.isStatic(method.modifiers)) false
            else if (!utilClass.isAssignableFrom(method.returnType)) false
            else when (method.parameterTypes.size) {
                0 -> true
                1 -> matchContextArg(method.parameterTypes[0], contextCandidates) != null
                else -> false
            }
        }
    }

    private fun matchContextArg(type: Class<*>, candidates: Array<Any?>): Any? =
        candidates.firstOrNull { it != null && type.isInstance(it) }

    private fun defaultValue(type: Class<*>): Any? = when {
        !type.isPrimitive -> null
        type == Boolean::class.javaPrimitiveType -> false
        type == Char::class.javaPrimitiveType -> '\u0000'
        type == Byte::class.javaPrimitiveType -> 0.toByte()
        type == Short::class.javaPrimitiveType -> 0.toShort()
        type == Int::class.javaPrimitiveType -> 0
        type == Long::class.javaPrimitiveType -> 0L
        type == Float::class.javaPrimitiveType -> 0f
        type == Double::class.javaPrimitiveType -> 0.0
        else -> null
    }

    private fun logConstructors(clazz: Class<*>) {
        for (constructor in clazz.declaredConstructors) {
            val types = constructor.parameterTypes.joinToString(", ") { it.name }
            Log.i(TAG, "可用构造器: ${clazz.name}($types)")
        }
    }

    /**
     * dry-run：只构造 `CaptchaDialogUtil`、读取视图字段、检查方法是否存在，
     * 不调用视图 `k()`，不写字段，也不回报结果。
     */
    fun dryRun() {
        if (!CaptchaSettings.autoSlideEnabled) {
            Log.i(TAG, "dry-run 跳过：自动验证开关未开启")
            return
        }
        val utilClass = dialogUtilClass
            ?: resolveFirst(candidates(DIALOG_UTIL_CLASSES, "CaptchaDialogUtil", "activity.CaptchaDialogUtil"))
            ?: run {
                Log.i(TAG, "dry-run 跳过：未找到 CaptchaDialogUtil")
                return
            }
        val context = ApplicationHook.appContext ?: run {
            Log.i(TAG, "dry-run 跳过：context 为空")
            return
        }
        Log.i(TAG, "dry-run 开始: ${utilClass.name}")
        Log.i(TAG, "dry-run 类型: interface=${utilClass.isInterface}, abstract=${Modifier.isAbstract(utilClass.modifiers)}")
        dumpStructure(utilClass)
        resolveFirst(CAPTCHA_DIALOG_CLASSES)?.let { dumpStructure(it) }
        if (utilClass.isInterface || Modifier.isAbstract(utilClass.modifiers)) {
            Log.i(TAG, "dry-run 结束: CaptchaDialogUtil 为抽象类/接口，改用 CaptchaDialog.show 接管")
            return
        }
        logConstructors(utilClass)
        runCatching {
            val util = createDialogUtil(utilClass, context)
            val view = readViewField(util)
            val builder = StringBuilder("dry-run 成功: util=${util.javaClass.simpleName}")
                .append(", 视图e=").append(view?.javaClass?.simpleName ?: "null")
                .append(", util方法[u=").append(hasMethod(utilClass, "u"))
                .append(", t=").append(hasMethod(utilClass, "t"))
                .append(", w=").append(hasMethod(utilClass, "w"))
                .append(", o=").append(hasMethod(utilClass, "o"))
                .append("]")
            if (view != null) {
                val viewClass = view.javaClass
                builder.append(", view方法[k=").append(hasMethod(viewClass, "k"))
                    .append(", w=").append(hasMethod(viewClass, "w"))
                    .append(", o=").append(hasMethod(viewClass, "o"))
                    .append("]")
            }
            Log.i(TAG, builder.toString())
        }.onFailure { Log.printStackTrace("$TAG#dry-run 失败", it) }
    }

    private fun hasMethod(clazz: Class<*>, name: String): Boolean =
        clazz.declaredMethods.any { it.name == name }

    /** dry-run 用：打印类字段与方法，便于确认真实结构。 */
    private fun dumpStructure(clazz: Class<*>) {
        runCatching {
            val fields = StringBuilder()
            var fieldCount = 0
            var current: Class<*>? = clazz
            while (current != null && current != Any::class.java) {
                for (field in current.declaredFields) {
                    if (field.isSynthetic || fieldCount >= 40) continue
                    if (fieldCount > 0) fields.append(", ")
                    fields.append(field.name).append(':').append(field.type.simpleName)
                    fieldCount++
                }
                current = current.superclass
            }
            Log.i(TAG, "${clazz.simpleName} 字段: $fields")

            val methods = StringBuilder()
            var methodCount = 0
            for (method in clazz.declaredMethods) {
                if (method.isSynthetic || methodCount >= 60) continue
                if (methodCount > 0) methods.append(", ")
                methods.append(method.name).append('(')
                methods.append(method.parameterTypes.joinToString(",") { it.simpleName })
                methods.append(")->").append(method.returnType.simpleName)
                methodCount++
            }
            Log.i(TAG, "${clazz.simpleName} 方法: $methods")
        }.onFailure { Log.printStackTrace("$TAG#打印类结构失败", it) }
    }

    // ------------------------------------------------------------------ Hook 安装

    private fun installHook(
        xposed: XposedInterface,
        executable: java.lang.reflect.Executable,
        interceptor: (XposedInterface.Chain) -> Any?,
    ) {
        CaptchaReflect.hook(xposed, executable, interceptor)?.let { hooks.add(it) }
    }
}
