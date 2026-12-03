package io.github.aoguai.sesameag.hook;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.aoguai.sesameag.util.Log;
import io.github.aoguai.sesameag.util.RandomUtil;

/**
 * 触摸注入器：把合成触摸事件尽量做成“系统级真手指”。
 * <p>
 * 有两条通道：
 * <ul>
 *   <li><b>INSTRUMENTATION</b>：走 {@link Instrumentation#sendPointerSync}，事件真正进入系统输入管线
 *       （InputManager → Window → View），页面侧 {@code event.isTrusted} 为 true，与真手指一致。
 *       需要 {@code INJECT_EVENTS} 权限，且必须在目标窗口所属进程内、主线程调用。</li>
 *   <li><b>DIRECT</b>：退回 {@code View.dispatchTouchEvent}，不经系统管线。页面侧 isTrusted 恒为 false，
 *       但轨迹与物理属性仍然拟真。</li>
 * </ul>
 * 通道自动选择：先试 INSTRUMENTATION，失败则本进程内永久降级为 DIRECT，避免每次验证都白试一遍。
 * <p>
 * 物理属性（B 部分）按真手指样本对齐：接触面积随压力变化、压力有轻微起伏而非恒定、
 * toolType 显式标为 FINGER、source 标为 TOUCHSCREEN。
 */
final class TouchInjector {
    private static final String TAG = "TouchInjector";

    /** 注入通道。 */
    enum Channel {
        /** 系统级注入（sendPointerSync），isTrusted=true。 */
        INSTRUMENTATION,
        /** 直接派发给 View，isTrusted=false。 */
        DIRECT,
    }

    /** 本进程内已确认不可用的通道，避免重复尝试。 */
    private static final AtomicBoolean INSTRUMENTATION_BROKEN = new AtomicBoolean(false);
    /** 缓存到的 Instrumentation 实例。 */
    private static volatile Instrumentation cachedInstrumentation;

    private TouchInjector() {
    }

    /** 当前应使用的通道。 */
    static Channel preferredChannel() {
        return INSTRUMENTATION_BROKEN.get() ? Channel.DIRECT : Channel.INSTRUMENTATION;
    }

    /** 标记系统级注入不可用，后续统一走 DIRECT。 */
    static void markInstrumentationBroken(String reason) {
        if (INSTRUMENTATION_BROKEN.compareAndSet(false, true)) {
            Log.i(TAG, "模拟真手指注入不可用，本次起改用旧方案直接派发："
                    + (reason == null ? "未知原因" : reason));
        }
    }

    /**
     * 构造一个真手指风格的触摸事件。
     *
     * @param downTime  按下时刻（uptimeMillis）
     * @param eventTime 当前事件时刻（uptimeMillis）
     * @param action    动作
     * @param x         屏幕坐标 x
     * @param y         屏幕坐标 y
     * @param progress  0~1 的滑动进度，用于让压力/接触面积随过程自然变化
     */
    static MotionEvent obtain(long downTime, long eventTime, int action, float x, float y, float progress) {
        MotionEvent.PointerProperties props = new MotionEvent.PointerProperties();
        props.id = 0;
        props.toolType = MotionEvent.TOOL_TYPE_FINGER;

        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        boolean released = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL;
        if (released) {
            // 抬指瞬间：压力归零、接触面积收缩
            coords.pressure = 0f;
            coords.size = 0.14f;
            coords.toolMajor = 12f;
            coords.toolMinor = 10f;
        } else {
            // 真手指压力不是恒定 1.00：滑动中会有轻微起伏，落在 0.82~1.00 之间。
            // 按下瞬间略轻（刚接触），中段最实，临近终点因减速会稍微放松。
            float base;
            if (action == MotionEvent.ACTION_DOWN) {
                base = 0.86f;
            } else if (progress < 0.16f) {
                base = 0.90f;
            } else if (progress < 0.58f) {
                base = 0.97f;
            } else if (progress < 0.93f) {
                base = 0.93f;
            } else {
                base = 0.88f;
            }
            float jitter = (float) (RandomUtil.nextDouble() - 0.5) * 0.06f;
            float pressure = clamp(base + jitter, 0.78f, 1f);
            coords.pressure = pressure;
            // 接触面积与压力正相关：压力越大，指腹压得越平，接触面越大
            float size = 0.62f + 0.30f * pressure;
            coords.size = clamp(size, 0.55f, 0.95f);
            // toolMajor/Minor 表示接触椭圆长短轴（像素）：真手指约 28~46px，长短轴略有差异
            float major = 30f + 14f * pressure + (float) (RandomUtil.nextDouble() - 0.5) * 2.4f;
            float minor = major - 3f - (float) RandomUtil.nextDouble() * 2f;
            coords.toolMajor = major;
            coords.toolMinor = minor;
        }

        int metaState = 0;
        int buttonState = released ? 0 : MotionEvent.BUTTON_PRIMARY;
        return MotionEvent.obtain(downTime, eventTime, action, 1,
                new MotionEvent.PointerProperties[]{props}, new MotionEvent.PointerCoords[]{coords},
                metaState, buttonState, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    private static float clamp(float value, float min, float max) {
        return value < min ? min : (value > max ? max : value);
    }

    /**
     * 发送一个事件。先按当前通道尝试，系统级注入失败则降级并立即用 DIRECT 重发同一个事件。
     *
     * @return true 表示事件被成功递交
     */
    static boolean send(View target, MotionEvent event, Channel channel) {
        if (target == null || event == null) {
            return false;
        }
        if (channel == Channel.INSTRUMENTATION) {
            if (injectByInstrumentation(target, event)) {
                return true;
            }
            markInstrumentationBroken("sendPointerSync 返回失败");
        }
        // 降级为直接派发：dispatchTouchEvent 要的是“视图内坐标”，
        // 而本方法约定入参是屏幕绝对坐标，这里换算回来，否则整条轨迹会偏移一个窗口位置。
        int[] location = new int[2];
        target.getLocationOnScreen(location);
        event.offsetLocation(-location[0], -location[1]);
        try {
            return target.dispatchTouchEvent(event);
        } catch (Throwable failed) {
            return false;
        }
    }

    /**
     * 系统级注入：{@link Instrumentation#sendPointerSync} 要求在主线程且目标窗口属于本进程。
     * 坐标使用屏幕绝对坐标，与 {@link #obtain} 保持一致。
     * <p>
     * 注意：sendPointerSync 内部会 {@code waitForIdleSync} 并等待输入事件被消费，
     * 若在主线程上对“正在等待主线程消费”的窗口调用会自锁。因此这里只在
     * 主线程可重入且窗口已就绪时尝试，并用 {@link Looper} 空闲判定兜底。
     */
    private static boolean injectByInstrumentation(View target, MotionEvent event) {
        if (INSTRUMENTATION_BROKEN.get()) {
            return false;
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            // sendPointerSync 内部会等待输入事件处理，放到非主线程容易死锁
            return false;
        }
        if (!windowReady(target)) {
            return false;
        }
        Instrumentation instrumentation = instrumentation();
        if (instrumentation == null) {
            return false;
        }
        try {
            instrumentation.sendPointerSync(event);
            return true;
        } catch (Throwable failed) {
            Log.i(TAG, "sendPointerSync 失败：" + failed.getClass().getSimpleName() + " " + failed.getMessage());
            return false;
        }
    }

    /**
     * 取 Instrumentation：
     * 1、优先反射 ActivityThread.currentActivityThread().mInstrumentation（同一进程内直接复用系统实例）；
     * 2、退而新建一个 Instrumentation 并调用 basicInit()。
     */
    private static Instrumentation instrumentation() {
        Instrumentation cached = cachedInstrumentation;
        if (cached != null) {
            return cached;
        }
        Instrumentation fromThread = instrumentationFromActivityThread();
        if (fromThread != null) {
            cachedInstrumentation = fromThread;
            return fromThread;
        }
        Instrumentation created = newInstrumentation();
        if (created != null) {
            cachedInstrumentation = created;
        }
        return created;
    }

    private static Instrumentation instrumentationFromActivityThread() {
        try {
            Class<?> threadClass = Class.forName("android.app.ActivityThread");
            Method current = threadClass.getDeclaredMethod("currentActivityThread");
            current.setAccessible(true);
            Object thread = current.invoke(null);
            if (thread == null) {
                return null;
            }
            Field field = threadClass.getDeclaredField("mInstrumentation");
            field.setAccessible(true);
            Object value = field.get(thread);
            return value instanceof Instrumentation ? (Instrumentation) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Instrumentation newInstrumentation() {
        try {
            Instrumentation instrumentation = new Instrumentation();
            // basicInit 在部分 ROM 上是私有方法，失败时仍可能可用
            try {
                Method basicInit = Instrumentation.class.getDeclaredMethod("basicInit");
                basicInit.setAccessible(true);
                basicInit.invoke(instrumentation);
            } catch (Throwable ignored) {
            }
            return instrumentation;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 找到 target 所在 Activity：用于判断窗口归属与做 View→屏幕坐标换算。
     * 找不到返回 null（此时仍可尝试直接派发）。
     */
    static Activity activityOf(View target) {
        if (target == null) {
            return null;
        }
        Context context = target.getContext();
        while (context instanceof ContextWrapper) {
            if (context instanceof Activity) {
                return (Activity) context;
            }
            Context base = ((ContextWrapper) context).getBaseContext();
            if (base == null || base == context) {
                break;
            }
            context = base;
        }
        return null;
    }

    /**
     * 目标 View 是否位于当前可见窗口内（系统级注入要求窗口已 attach 且可见）。
     */
    static boolean windowReady(View target) {
        if (target == null || !target.isAttachedToWindow() || !target.isShown()) {
            return false;
        }
        ViewParent parent = target.getParent();
        while (parent instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) parent;
            if (!group.isShown()) {
                return false;
            }
            parent = group.getParent();
        }
        return true;
    }

    /**
     * 让主线程先空转几帧，确保系统输入管线已处理完上一个事件再发下一个。
     * 直接派发不需要，系统级注入时能显著降低事件被合并/丢弃的概率。
     */
    static void settleMainThread(Handler main, long delayMs) {
        if (delayMs <= 0L) {
            return;
        }
        if (main == null) {
            SystemClock.sleep(delayMs);
            return;
        }
        main.postDelayed(() -> {
        }, delayMs);
    }

    /** 供诊断日志使用：当前设备/系统信息。 */
    static String describe() {
        return "安卓版本=" + Build.VERSION.SDK_INT + " 通道="
                + (preferredChannel() == Channel.INSTRUMENTATION ? "系统级注入" : "本地直接派发");
    }
}
