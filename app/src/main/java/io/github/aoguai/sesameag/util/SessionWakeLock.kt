package io.github.aoguai.sesameag.util

import android.content.Context

/**
 * 会话级保活锁。
 *
 * 与 [WakeLockManager] 的单次 lease 不同：这把锁在宿主进程初始化时就获取，并持续续期，
 * 覆盖「等待下一次调度」的阶段。原因是被系统冻结的进程不会执行协程和定时器，
 * 如果只在任务开始时才拿锁，等待期间的进程早已被冻结，到点也不会醒来执行。
 *
 * 参考 Dragon813/Sesame-GR：它在宿主 Service 初始化时 acquire 一把无超时的
 * PARTIAL_WAKE_LOCK 并长期持有，后台执行才完整可用。
 */
object SessionWakeLock {
    /** 单次持有长度；到期前由 [refresh] 续期，进程存活期间保持不断。 */
    private const val HOLD_MS = 12 * 60 * 60 * 1000L

    private var lease: WakeLockManager.WakeLockLease? = null
    private var appCtx: Context? = null

    @Synchronized
    fun acquire(context: Context) {
        appCtx = context.applicationContext ?: context
        val current = lease
        if (current != null && current.renew(HOLD_MS)) return
        lease = WakeLockManager.acquire(
            context = appCtx!!,
            timeoutMs = HOLD_MS,
            source = "session",
            scheduleId = null,
        )
    }

    /** 续期；没有存过 Context 时静默跳过（进程没起来就没必要保活）。 */
    @Synchronized
    fun refresh() {
        val ctx = appCtx ?: return
        acquire(ctx)
    }

    @Synchronized
    fun release() {
        lease?.close()
        lease = null
    }
}
