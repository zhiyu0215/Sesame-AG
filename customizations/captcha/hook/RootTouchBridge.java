package io.github.aoguai.sesameag.hook;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Looper;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.aoguai.sesameag.ICallback;
import io.github.aoguai.sesameag.ICommandService;
import io.github.aoguai.sesameag.util.Log;

/**
 * 通过主应用的 root / Shizuku 通道执行 shell 命令，用于以 shell(uid 2000) 身份注入触摸。
 * <p>
 * 为什么需要它：{@code Instrumentation.sendPointerSync} 需要 {@code INJECT_EVENTS} 权限
 * （signature|privileged），普通应用拿不到，必然失败。而 shell 身份天然持有该权限，
 * 用 {@code input motionevent / input swipe} 注入的事件在页面侧同样是 {@code isTrusted=true}。
 * <p>
 * hook 代码运行在目标应用进程内，本身没有 root；这里通过绑定主应用导出的
 * {@code CommandService}（AIDL）把命令交给它执行，主应用侧再走 SafeRootShell / ShizukuShell。
 */
final class RootTouchBridge {

    private static final String TAG = "RootTouchBridge";
    private static final String PKG = "io.github.aoguai.sesameag";
    private static final String SERVICE = "io.github.aoguai.sesameag.service.CommandService";
    private static final String ACTION = "io.github.aoguai.sesameag.action.BIND_COMMAND_SERVICE";

    /** 绑定成功后的 AIDL 代理；volatile 供任意线程读取。 */
    private static volatile ICommandService sService;
    private static volatile boolean sBinding;
    /** 已确认不可用（无 root/Shizuku、绑定失败等），本次进程内不再重试。 */
    private static final AtomicBoolean UNAVAILABLE = new AtomicBoolean(false);
    private static volatile String sLastError = "";

    private RootTouchBridge() {
    }

    static boolean isAvailable() {
        return !UNAVAILABLE.get();
    }

    /** 命令通道是否已连接完成。 */
    static boolean isBound() {
        return sService != null;
    }

    /**
     * 等待绑定完成，最多等 {@code timeoutMillis} 毫秒。
     *
     * <p>{@code bindService} 的 {@code ServiceConnection} 回调是异步投递到主线程的，
     * 因此刚发起绑定后不能立即断言"不可用"，需要等回调到达。
     * 不能阻塞主线程太久，这里用短间隔轮询。
     */
    static boolean waitBound(long timeoutMillis) {
        if (sService != null) {
            return true;
        }
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMillis);
        while (System.currentTimeMillis() < deadline) {
            if (sService != null) {
                return true;
            }
            if (UNAVAILABLE.get()) {
                return false;
            }
            try {
                Thread.sleep(25L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return sService != null;
            }
        }
        return sService != null;
    }

    static String lastError() {
        String e = sLastError;
        return e == null || e.length() == 0 ? "未知原因" : e;
    }

    private static void markUnavailable(String reason) {
        if (UNAVAILABLE.compareAndSet(false, true)) {
            sLastError = reason == null ? "未知原因" : reason;
            sService = null;
            Log.i(TAG, "root/Shizuku 通道不可用，触摸注入退回直接派发：" + sLastError);
        }
    }

    /**
     * 绑定主应用的 CommandService。必须在主线程调用（bindService 的回调依赖主线程 Looper）。
     *
     * @return 立即返回当前是否已可用；真正的绑定结果在后台完成，后续 {@link #exec} 会等到就绪。
     */
    static boolean ensureBound(Context context) {
        if (UNAVAILABLE.get()) {
            return false;
        }
        if (sService != null) {
            return true;
        }
        if (context == null) {
            markUnavailable("拿不到目标应用的 Context");
            return false;
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            markUnavailable("绑定 CommandService 必须在主线程调用");
            return false;
        }
        synchronized (RootTouchBridge.class) {
            if (sBinding || sService != null || UNAVAILABLE.get()) {
                return sService != null;
            }
            sBinding = true;
        }
        Log.i(TAG, "开始绑定 root/Shizuku 命令通道：" + PKG + "/" + SERVICE);
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(PKG, SERVICE));
            intent.setAction(ACTION);
            boolean ok = context.getApplicationContext().bindService(
                    intent, new ServiceConnection() {
                        @Override
                        public void onServiceConnected(ComponentName name, IBinder binder) {
                            try {
                                sService = ICommandService.Stub.asInterface(binder);
                                Log.i(TAG, "已连接 root/Shizuku 命令通道");
                            } catch (Throwable failed) {
                                markUnavailable("绑定命令通道失败：" + failed);
                            }
                        }

                        @Override
                        public void onServiceDisconnected(ComponentName name) {
                            sService = null;
                        }
                    },
                    Context.BIND_AUTO_CREATE);
            if (!ok) {
                markUnavailable("主应用未提供命令通道（bindService 返回 false）");
            }
        } catch (Throwable failed) {
            markUnavailable("绑定命令通道异常：" + failed.getClass().getSimpleName());
        } finally {
            synchronized (RootTouchBridge.class) {
                sBinding = false;
            }
        }
        return sService != null;
    }

    /**
     * 在 root / Shizuku 通道执行一条 shell 命令，同步等待结果。
     * 不能在主线程调用（会阻塞等待 binder 回调）。
     *
     * @return 命令是否执行成功（退出码 0）
     */
    static boolean exec(String command, long timeoutMillis) {
        if (UNAVAILABLE.get() || command == null || command.length() == 0) {
            return false;
        }
        ICommandService service = sService;
        if (service == null) {
            sLastError = "命令通道尚未连接";
            return false;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            sLastError = "exec 不能在主线程调用";
            return false;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] ok = new boolean[]{false};
        final String[] error = new String[]{null};
        try {
            service.executeCommand(command, new ICallback.Stub() {
                @Override
                public void onSuccess(String output) {
                    ok[0] = true;
                    latch.countDown();
                }

                @Override
                public void onError(String message) {
                    error[0] = message;
                    latch.countDown();
                }
            });
            if (!latch.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
                sLastError = "命令执行超时（" + timeoutMillis + "ms）";
                return false;
            }
        } catch (Throwable failed) {
            sLastError = "命令执行异常：" + failed.getClass().getSimpleName();
            if (failed.getMessage() != null && !UNAVAILABLE.get()) {
                markUnavailable("命令执行异常：" + failed.getMessage());
            }
            return false;
        }
        if (!ok[0]) {
            sLastError = error[0] == null ? "命令执行被拒绝" : error[0];
            return false;
        }
        return true;
    }
}