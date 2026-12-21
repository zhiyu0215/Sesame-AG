package io.github.aoguai.sesameag.util

import android.content.Context
import io.github.aoguai.sesameag.hook.keepalive.PersistentScheduleDefaults
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 任务执行期间的 CPU 保活守卫。
 *
 * 为什么必须有：宿主（支付宝）在后台时进程会被系统降为 cached 并被冻结（Android 12+ 的
 * cached app freezer），或在熄屏后进入深度休眠。进程一被冻结，所有线程（包括正在跑的任务
 * 协程与同步 Binder 调用）都会静止，表现为「切到后台任务就暂停，回到前台接着跑」。
 * 持有 PARTIAL_WAKE_LOCK 的进程不会被判定为可冻结进程，因此执行期必须持锁并在执行
 * 过程中持续续期（单次 acquire 有超时，任务跑得久就会过期释放）。
 *
 * 与「保持唤醒」开关的区别：那个是用户偏好；这里是执行正确性的前提，默认开启，
 * 用户可在设置里关闭以换取省电（代价是后台可能被冻结）。
 */
object ExecutionWakeGuard {
    private const val TAG = "ExecutionWakeGuard"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    class Guard internal constructor(
        private val lease: WakeLockManager.WakeLockLease,
        private val renewal: Job,
        private val source: String,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            renewal.cancel()
            lease.close()
            Log.record(TAG, "🛡️ 执行期保活已结束[source=$source]")
        }
    }

    /**
     * 执行前调用，[AutoCloseable.close] 释放。拿不到锁时返回 null，不影响任务继续。
     */
    fun start(
        context: Context?,
        source: String,
        scheduleId: String? = null,
        timeoutMs: Long = PersistentScheduleDefaults.TASK_EXECUTION_WAKELOCK_MS,
    ): Guard? {
        if (context == null) return null
        val lease = WakeLockManager.acquire(
            context = context,
            timeoutMs = timeoutMs,
            source = source,
            scheduleId = scheduleId,
        )
        // 锁续期：每次在到期前一半时间重新 acquire 同等时长，直到守卫关闭。
        val renewal = scope.launch {
            while (isActive) {
                delay((timeoutMs / 2).coerceAtLeast(1_000L))
                if (!lease.renew(timeoutMs)) {
                    Log.record(TAG, "⚠️ 执行期保活续期失败，任务可能被系统冻结[source=$source]")
                    break
                }
            }
        }
        Log.record(TAG, "🛡️ 执行期保活已启动[source=$source timeout=${timeoutMs}ms]")
        return Guard(lease, renewal, source)
    }
}
