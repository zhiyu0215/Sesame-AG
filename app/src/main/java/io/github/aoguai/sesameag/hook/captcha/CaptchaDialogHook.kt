package io.github.aoguai.sesameag.hook.captcha

import android.app.Dialog
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import io.github.aoguai.sesameag.util.Log
import io.github.libxposed.api.XposedInterface

/**
 * 支付宝滑块验证码 Hook 工具（UI 层拦截）。
 *
 * 核心策略：Hook `CaptchaDialog.show()`，在窗口显示之后读取弹窗文本；
 * 命中"请检查是否使用了代理软件或VPN"这类风控提示时直接 `dismiss()` 关掉，
 * 避免一次次卡在无意义的提示弹窗上。
 *
 * 开关由 [CaptchaSettings] 控制的 `autoSlideCaptchaEnabled` 统一管理，
 * 关闭时调用 [uninstall] 卸载 Hook。
 */
internal object CaptchaDialogHook {
    private const val TAG = "CaptchaDialogHook"

    /** 验证码对话框类名。 */
    private const val CLASS_CAPTCHA_DIALOG = "com.alipay.rdssecuritysdk.v3.captcha.view.CaptchaDialog"

    /** 命中这些文案就关闭弹窗（风控代理提示）。 */
    private const val PROXY_TEXT = "请检查是否使用了代理软件或VPN"

    private var handle: XposedInterface.HookHandle? = null

    private var savedClassLoader: ClassLoader? = null

    /** 初始化：只记录 ClassLoader，真正的 Hook 在配置就绪后由 [update] 应用。 */
    fun setup(classLoader: ClassLoader) {
        savedClassLoader = classLoader
        Log.i(TAG, "验证码 Dialog Hook 初始化完成")
    }

    /** 按开关状态同步 Hook：先卸载旧的，再按需安装。 */
    fun update(enableUi: Boolean) {
        val classLoader = savedClassLoader ?: run {
            Log.error(TAG, "ClassLoader 未初始化，请先调用 setup()")
            return
        }
        Log.i(TAG, "更新验证码 Dialog Hook 状态: UI层拦截=${if (enableUi) "开启" else "关闭"}")
        uninstall()
        if (enableUi) handle = hookShowAndClose(classLoader)
    }

    fun uninstall() {
        handle?.unhook()
        handle = null
    }

    private fun hookShowAndClose(classLoader: ClassLoader): XposedInterface.HookHandle? {
        val xposed = PuzzleCaptchaHook.xposedOrNull()
        if (xposed == null) {
            Log.error(TAG, "Xposed 接口不可用，跳过 CaptchaDialog.show()")
            return null
        }
        val dialogClass = CaptchaReflect.classByName(classLoader, CLASS_CAPTCHA_DIALOG) ?: run {
            Log.i(TAG, "目标版本不存在 $CLASS_CAPTCHA_DIALOG，跳过 UI 层拦截")
            return null
        }
        val showMethod = CaptchaReflect.findMethod(dialogClass, "show") ?: run {
            Log.i(TAG, "CaptchaDialog 没有 show()，跳过 UI 层拦截")
            return null
        }
        val hookHandle = CaptchaReflect.hook(xposed, showMethod) { chain ->
            val result = chain.proceed()
            runCatching { afterShow(chain.thisObject) }
            result
        }
        if (hookHandle != null) Log.i(TAG, "已 Hook CaptchaDialog.show()")
        return hookHandle
    }

    private fun afterShow(dialogObj: Any?) {
        if (dialogObj == null) return
        // 总开关关闭时完全保留原生流程，不采集、不关闭弹窗。
        if (!CaptchaSettings.autoSlideEnabled) return
        val info = StringBuilder()
        info.append("===== 支付宝 CaptchaDialog 信息 =====\n")
        info.append("对话框类名：").append(dialogObj.javaClass.name).append("\n")
        val dialog = getDialogInstance(dialogObj) ?: run {
            Log.error(TAG, "无法获取 Dialog 实例，关闭失败")
            return
        }
        CaptchaWindows.registerDialog(dialog)
        collectDialogInfo(dialog, info)
        Log.i(TAG, "\n$info")
        if (info.contains(PROXY_TEXT)) {
            Log.record("包含\"$PROXY_TEXT\"，关闭对话框")
            runCatching { dialog.dismiss() }
        }
        Log.record("执行了弹窗检测 hookCaptchaDialogShowAndClose()")
    }

    /** 获取 Dialog 实例（兼容直接实例和反射获取）。 */
    private fun getDialogInstance(dialogObj: Any): Dialog? {
        if (dialogObj is Dialog) return dialogObj
        return try {
            CaptchaReflect.readField(dialogObj, "mDialog") as? Dialog
        } catch (e: Exception) {
            Log.error(TAG, "反射获取 Dialog 实例失败：${e.message}")
            null
        }
    }

    /** 收集对话框信息：上下文、系统标题/消息、所有 TextView 文本。 */
    private fun collectDialogInfo(dialog: Dialog, info: StringBuilder) {
        try {
            val contextField = CaptchaReflect.findField(dialog.javaClass.superclass, "mContext")
            contextField?.isAccessible = true
            val context = contextField?.get(dialog) as? Context
            info.append("所属上下文：").append(context?.javaClass?.name ?: "null").append("\n")
        } catch (e: Exception) {
            info.append("所属上下文：获取失败 - ").append(e.message).append("\n")
        }
        val titleView = dialog.findViewById<TextView>(android.R.id.title)
        info.append("系统标题：").append(titleView?.text?.toString()?.trim() ?: "无").append("\n")
        val messageView = dialog.findViewById<TextView>(android.R.id.message)
        info.append("系统消息：").append(messageView?.text?.toString()?.trim() ?: "无").append("\n")
        info.append("===== 自定义布局文本 =====\n")
        val rootView = dialog.window?.decorView?.rootView
        if (rootView != null) collectAllTextViewText(rootView, info)
    }

    fun collectAllTextViewText(rootView: View, info: StringBuilder) {
        if (rootView is ViewGroup) {
            for (i in 0 until rootView.childCount) collectAllTextViewText(rootView.getChildAt(i), info)
        } else if (rootView is TextView) {
            val text = rootView.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) info.append("TextView：").append(text).append("\n")
        }
    }
}
