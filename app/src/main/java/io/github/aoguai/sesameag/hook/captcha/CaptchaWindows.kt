package io.github.aoguai.sesameag.hook.captcha

import android.app.Activity
import android.app.Dialog
import io.github.aoguai.sesameag.util.Log
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 验证码识别需要的窗口视图清单：栈顶 Activity + 当前显示中的对话框。
 *
 * GR 用整套 `SimplePageManager` 维护页面/弹窗栈；这里只保留验证码扫描真正需要的两件事，
 * 由 Hook 层在 `Activity.onResume/onDestroy` 与 `Dialog.show/dismiss` 上回调更新，
 * 全部用弱引用持有，不会拖住页面生命周期。
 */
internal object CaptchaWindows {
    private const val TAG = "CaptchaWindows"

    @Volatile
    private var topActivity = WeakReference<Activity>(null)

    private val dialogs = CopyOnWriteArrayList<WeakReference<Dialog>>()

    fun updateTop(activity: Activity?) {
        if (activity == null) return
        topActivity = WeakReference(activity)
    }

    fun clearTop(activity: Activity?) {
        val current = topActivity.get()
        if (current == null || current === activity) topActivity = WeakReference(null)
    }

    fun topActivity(): Activity? {
        val activity = topActivity.get() ?: return null
        return if (activity.isFinishing) null else activity
    }

    fun registerDialog(dialog: Dialog?) {
        if (dialog == null) return
        prune()
        dialogs.add(WeakReference(dialog))
    }

    fun unregisterDialog(dialog: Dialog?) {
        if (dialog == null) return
        dialogs.removeAll { it.get() == null || it.get() === dialog }
    }

    fun dialogs(): List<WeakReference<Dialog>> {
        prune()
        return ArrayList(dialogs)
    }

    private fun prune() {
        dialogs.removeAll { ref ->
            val dialog = ref.get()
            dialog == null
        }
    }

    /** 安装窗口追踪 Hook：Activity 前后台与对话框显隐。 */
    fun install(xposed: XposedInterface, classLoader: ClassLoader) {
        val activityClass = CaptchaReflect.classByName(classLoader, "android.app.Activity")
        if (activityClass != null) {
            hookNoArg(xposed, activityClass, "onResume") { proxy ->
                updateTop(proxy as? Activity)
                Log.i(TAG, "栈顶页面更新: ${(proxy as? Activity)?.javaClass?.simpleName}")
            }
            hookNoArg(xposed, activityClass, "onDestroy") { proxy ->
                clearTop(proxy as? Activity)
            }
        } else {
            Log.i(TAG, "未找到 android.app.Activity，页面追踪不可用")
        }
        val dialogClass = CaptchaReflect.classByName(classLoader, "android.app.Dialog")
        if (dialogClass != null) {
            hookNoArg(xposed, dialogClass, "show") { proxy -> registerDialog(proxy as? Dialog) }
            hookNoArg(xposed, dialogClass, "dismiss") { proxy -> unregisterDialog(proxy as? Dialog) }
        }
    }

    private fun hookNoArg(
        xposed: XposedInterface,
        clazz: Class<*>,
        name: String,
        after: (Any?) -> Unit,
    ) {
        val method = CaptchaReflect.findMethod(clazz, name) ?: run {
            Log.i(TAG, "跳过不存在的窗口方法: ${clazz.name}#$name")
            return
        }
        CaptchaReflect.hook(xposed, method) { chain ->
            val result = chain.proceed()
            runCatching { after(chain.thisObject) }
            result
        }
    }
}
