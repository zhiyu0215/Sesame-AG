package io.github.aoguai.sesameag.hook;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.List;

import io.github.aoguai.sesameag.util.Log;

/**
 * 通过 root / Shizuku 执行 shell {@code input} 命令来注入滑动。
 *
 * <p>为什么不用 {@code Instrumentation.sendPointerSync}：它需要 {@code INJECT_EVENTS}
 * 权限（signature|privileged，普通应用拿不到），且禁止在主线程调用。
 * 走 shell 的 {@code input} 命令由 shell(uid 2000) 或 root 执行，
 * 事件同样进入系统 InputManager，页面侧 {@code isTrusted} 为 true。
 */
final class RootSwipe {
    private static final String TAG = "RootSwipe";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** 逐帧注入最多抽取多少帧：每帧要 fork 一次 input 进程，太多会拖到数秒。 */
    private static final int MAX_FRAMES = 14;
    private static final int MIN_FRAMES = 8;

    private RootSwipe() {
    }

    /** root/Shizuku 通道是否可用（已绑定且未标记失败）。 */
    static boolean available(Context context) {
        if (!RootTouchBridge.isAvailable()) {
            Log.i(TAG, "root/Shizuku 通道已标记不可用：" + RootTouchBridge.lastError());
            return false;
        }
        if (RootTouchBridge.isBound()) {
            Log.i(TAG, "root/Shizuku 通道就绪，本次用 shell input 注入");
            return true;
        }
        // 绑定必须发生在主线程（ServiceConnection 回调也回主线程）。
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Log.i(TAG, "当前不是主线程，无法发起 CommandService 绑定");
            return false;
        }
        // 首次调用时绑定是异步的，同步等一小会儿，绑定成功就能立刻用上，
        // 避免第一次验证必然退回旧方案。
        RootTouchBridge.ensureBound(context);
        boolean bound = RootTouchBridge.waitBound(1200L);
        Log.i(TAG, bound
                ? "root/Shizuku 通道已连接（本次绑定成功）"
                : "root/Shizuku 通道未连接：" + RootTouchBridge.lastError());
        return bound;
    }

    /**
     * 把轨迹点抽稀成少量帧，拼成一条 shell 脚本顺序执行。
     *
     * @param steps 每项为 {相对按下时刻的延迟ms, 屏幕x, 屏幕y}
     */
    static String buildScript(List<float[]> steps) {
        if (steps == null || steps.isEmpty()) {
            return null;
        }
        int total = steps.size();
        int frames = Math.max(MIN_FRAMES, Math.min(MAX_FRAMES, total));
        StringBuilder script = new StringBuilder();
        long prevDelay = 0L;
        for (int i = 0; i < frames; i++) {
            // 均匀抽样，首尾必须取到，保证起点终点精确。
            int index = (frames == 1) ? 0 : Math.round(i * (total - 1f) / (frames - 1f));
            float[] step = steps.get(index);
            long delay = (long) step[0];
            long waitMs = delay - prevDelay;
            prevDelay = delay;
            if (waitMs > 0L) {
                script.append("sleep ").append(String.format(java.util.Locale.US, "%.3f",
                        waitMs / 1000f)).append(" ; ");
            }
            String action = (i == 0) ? "DOWN" : (i == frames - 1 ? "UP" : "MOVE");
            script.append("input motionevent ").append(action).append(' ')
                    .append(Math.round(step[1])).append(' ')
                    .append(Math.round(step[2])).append(" ; ");
        }
        // 去掉尾部多余的分号
        if (script.length() > 3) {
            script.setLength(script.length() - 3);
        }
        return script.toString();
    }

    /**
     * 异步执行滑动注入。回调在主线程触发。
     *
     * @param steps    轨迹点，每项 {延迟ms, 屏幕x, 屏幕y}
     * @param duration 计划总时长（毫秒），供 swipe 回退路径使用
     */
    static void swipe(Context context, List<float[]> steps, long duration, Callback callback) {
        if (steps == null || steps.size() < 2) {
            MAIN.post(() -> callback.onDone(false, "轨迹点不足"));
            return;
        }
        float[] first = steps.get(0);
        float[] last = steps.get(steps.size() - 1);
        String script = buildScript(steps);
        String fallback = String.format(java.util.Locale.US, "input swipe %d %d %d %d %d",
                Math.round(first[1]), Math.round(first[2]),
                Math.round(last[1]), Math.round(last[2]), duration);

        new Thread(() -> {
            // 首选 input swipe：单个进程内完成 DOWN→MOVE→UP，downTime 一致，手势完整。
            // （逐帧 input motionevent 每条命令的 downTime 各不相同，可能被 InputManager 当作不同手势而丢弃 MOVE/UP。）
            boolean ok = RootTouchBridge.exec(fallback, 8000L);
            String reason = ok ? null : RootTouchBridge.lastError();
            if (!ok) {
                Log.i(TAG, "input swipe 不可用（" + reason + "），改用逐帧 motionevent");
                ok = RootTouchBridge.exec(script, 12000L);
                reason = ok ? null : RootTouchBridge.lastError();
            }
            final boolean done = ok;
            final String finalReason = reason;
            MAIN.post(() -> callback.onDone(done, finalReason));
        }, "RootSwipe").start();
    }

    interface Callback {
        void onDone(boolean success, String reason);
    }
}