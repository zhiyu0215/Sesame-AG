package io.github.aoguai.sesameag.hook.keepalive

import android.annotation.SuppressLint
import android.content.Context
import io.github.aoguai.sesameag.model.BaseModel
import io.github.aoguai.sesameag.util.ExecutionWakeGuard
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.TimeUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 协程调度器 - 基于 Coroutines 的进程内等待
 *
 * 核心思想：
 * 1. 保留进程存活时的线性等待逻辑。
 * 2. WakeLock 只覆盖任务执行窗口，不再覆盖整个长时间 delay。
 * 3. 使用协程结构化并发管理任务。
 */
object SmartSchedulerManager {
    private const val TAG = "SmartScheduler"

    // 独立的协程作用域，使用 SupervisorJob 确保单个任务崩溃不影响其他任务
    // 改为可重新创建
    private var _scope: CoroutineScope? = null
    private val scope: CoroutineScope
        get() {
            val s = _scope
            if (s != null && s.isActive) return s
            return CoroutineScope(Dispatchers.Default + SupervisorJob()).also { _scope = it }
        }

    // 管理所有正在运行的任务 Job，用于取消
    private val taskMap = ConcurrentHashMap<Int, Job>()
    // 命名任务映射，用于自动替换同名任务，防止重复调度逻辑堆积
    private val namedTasks = ConcurrentHashMap<String, Int>()
    private val taskIdGenerator = AtomicInteger(0)

    @SuppressLint("StaticFieldLeak")
    private var appContextRef: Context? = null

    // 初始化检查
    @Volatile
    private var isInitialized = false

    fun initialize(context: Context) {
        // 即使已初始化，如果 scope 被取消了也要允许恢复
        if (isInitialized && _scope?.isActive == true) return
        try {
            val appContext = context.applicationContext ?: context
            appContextRef = appContext
            isInitialized = true
            Log.record(TAG, "✅ 调度器已初始化 (Coroutines + 执行期保活)")
        } catch (e: Exception) {
            Log.error(TAG, "初始化失败: ${e.message}")
        }
    }

    /**
     * 调度任务
     * @param delayMillis 延迟毫秒数
     * @param taskName 任务名称（用于日志和覆盖旧任务）
     * @param block 要执行的代码块
     * @return 任务ID，可用于取消
     */
    fun schedule(delayMillis: Long, taskName: String = "未命名任务", block: () -> Unit): Int {
        if (!isInitialized) {
            Log.error(TAG, "调度失败：未初始化")
            return -1
        }

        // 自动替换同名任务，防止竞争导致的调度混乱
        namedTasks[taskName]?.let { oldTaskId ->
            cancelTask(oldTaskId)
        }

        val taskId = taskIdGenerator.incrementAndGet()
        namedTasks[taskName] = taskId

        val finalDelay = if (delayMillis < 0) 0L else delayMillis

        val job = scope.launch {
            var executionGuard: ExecutionWakeGuard.Guard? = null
            Log.record(TAG, "⏳ 任务调度: [$taskName] | ID:$taskId | 延迟: ${TimeUtil.formatDuration(finalDelay)}")
            Log.record( ">".repeat(40))

            try {
                // 公共定时器等待调用方指定的触发间隔，保留到点执行语义；不是额外业务限速。
                delay(finalDelay)

                if (isActive) {
                    Log.record(TAG, "▶️ 开始执行: [$taskName] | ID:$taskId")
                    val guardEnabled = BaseModel.backgroundExecutionGuard.value == true ||
                        BaseModel.stayAwake.value == true
                    // 执行期保活：调度触发后同样需要持锁续期，否则后台会被系统冻结。
                    val guard =
                        if (guardEnabled) {
                            ExecutionWakeGuard.start(
                                context = appContextRef,
                                source = "smart_scheduler:$taskName",
                                timeoutMs = PersistentScheduleDefaults.DEFAULT_EXECUTION_WAKELOCK_MS,
                            )
                        } else {
                            null
                        }
                    executionGuard = guard
                    // 调度回调不触碰 UI，保持在后台调度执行，避免占用宿主主线程造成 ANR。
                    try {
                        block()
                    } catch (e: Exception) {
                        Log.error(TAG, "❌ 任务执行异常 [$taskName]: ${e.message}")
                    } finally {
                        executionGuard?.close()
                    }
                }
            } catch (e: CancellationException) {
                Log.record(TAG, "🚫 任务已取消: [$taskName] | ID:$taskId")
            } finally {
                executionGuard?.close()
                taskMap.remove(taskId)
                if (namedTasks[taskName] == taskId) {
                    namedTasks.remove(taskName)
                }
            }
        }

        taskMap[taskId] = job
        return taskId
    }

    /**
     * 取消特定任务
     */
    fun cancelTask(taskId: Int) {
        taskMap[taskId]?.cancel()
        taskMap.remove(taskId)
    }

    /**
     * 取消所有任务
     */
    fun cancelAll() {
        Log.record(TAG, "正在取消所有任务...")
        taskMap.values.forEach { it.cancel() }
        taskMap.clear()
        namedTasks.clear()
    }

    fun cleanup() {
        _scope?.cancel()
        _scope = null
        cancelAll()
    }
}

