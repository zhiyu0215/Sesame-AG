package io.github.aoguai.sesameag.task.antForest

import io.github.aoguai.sesameag.data.Status
import io.github.aoguai.sesameag.data.StatusFlags
import io.github.aoguai.sesameag.hook.AccountSessionCoordinator
import io.github.aoguai.sesameag.hook.ApplicationHook
import io.github.aoguai.sesameag.hook.ApplicationHookConstants
import io.github.aoguai.sesameag.hook.keepalive.PersistentScheduleKind
import io.github.aoguai.sesameag.hook.keepalive.PersistentScheduleRegistry
import io.github.aoguai.sesameag.hook.keepalive.PersistentScheduleState
import io.github.aoguai.sesameag.hook.keepalive.UnifiedScheduler
import io.github.aoguai.sesameag.hook.rpc.RpcDailyCircuit
import io.github.aoguai.sesameag.model.BaseModel
import io.github.aoguai.sesameag.task.TaskCommon
import io.github.aoguai.sesameag.task.TaskExecutionReport
import io.github.aoguai.sesameag.task.common.DeferredReason
import io.github.aoguai.sesameag.task.common.TaskFlowActionResult
import io.github.aoguai.sesameag.task.common.TaskFlowExecutionState
import io.github.aoguai.sesameag.task.common.TaskFlowRunResult
import io.github.aoguai.sesameag.task.common.TaskRpcFailureType
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.TimeTriggerEvaluator
import io.github.aoguai.sesameag.util.TimeUtil
import io.github.aoguai.sesameag.util.TimeWindow
import io.github.aoguai.sesameag.util.UserDataStoreManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpRetryException
import java.util.Calendar
import java.util.Random

internal const val FOREST_READ_CHILD_KIND = "forest_read"

internal suspend fun AntForest.runForestReadWorkflow() = forestReadQueue.submit {
    val result = ForestRead.run()
    if (result.deferredReason == DeferredReason.TIME_WINDOW) {
        result.deferredUntil?.let { scheduleForestRead(it) }
    }
    if (result.failureType != null) {
        TaskExecutionReport.current()?.recordFlow(
            TaskFlowExecutionState(), "蚂蚁森林", "无纸阅读", TaskFlowRunResult(false, false, false, 1, failureCount = 1),
        )
    }
}

internal fun scheduleForestRead(triggerAtMs: Long) {
    val context = requireNotNull(ApplicationHook.appContext)
    val owner = AccountSessionCoordinator.currentUserId().orEmpty()
    val epoch = AccountSessionCoordinator.currentSessionEpoch()
    require(owner.isNotBlank() && epoch > 0)
    val midnight = Calendar.getInstance().apply {
        add(Calendar.DAY_OF_YEAR, 1)
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    if (triggerAtMs >= midnight) return
    val key = "forest_read_$owner"
    if (PersistentScheduleRegistry.listFresh().any {
        it.dedupeKey == key && it.ownerUserId == owner && it.sessionEpoch == epoch &&
            it.state in setOf(PersistentScheduleState.SCHEDULED, PersistentScheduleState.QUEUED, PersistentScheduleState.RUNNING)
    }) return
    val payload = JSONObject().put("child_kind", FOREST_READ_CHILD_KIND).put("owner_user_id", owner)
        .put("session_epoch", epoch).put("day", System.currentTimeMillis())
    val schedule = UnifiedScheduler.schedulePersistentTrigger(
        context = context, name = "森林无纸阅读", kind = PersistentScheduleKind.MODULE_CHILD,
        triggerAtMs = triggerAtMs, dedupeKey = key, payloadJson = payload.toString(),
        toleranceMs = midnight - triggerAtMs, ownerUserId = owner, sessionEpoch = epoch,
    )
    check(schedule.state == PersistentScheduleState.SCHEDULED) { "森林阅读续接注册失败: ${schedule.lastError}" }
}

/**
 * 无纸阅读：一次运行连续读到服务端当日上限。
 *
 * 逐章只做 400~1200ms 的阅读节奏等待，上报的阅读时长在 333~1000s 之间随机
 * （服务端按上报时长结算能量），因此整轮上百章也能在几分钟内读完。
 * 读满后写入今日完成标记并记录次数，后续运行识别到标记直接跳过。
 */
internal object ForestRead {
    private const val TAG = "无纸阅读"
    private const val STATE_KEY = "forest_read_state"
    private const val FINISHED_KEY = "forest_read_finished_books"
    private const val DONE_COUNT_KEY = "doneCount"
    /** 进度查询降频：每 5 章查一次（能量按差值累计，跳章查询不丢数） */
    private const val CHECK_EVERY_CHAPTERS = 5
    /** 临近满额（剩余 ≤ 8g）时恢复每章查询，避免满额后继续白读 */
    private const val NEAR_FULL_MARGIN = 8
    private const val NO_GAIN_CHAPTER_LIMIT = 6
    private const val NO_DATA_CHAPTER_LIMIT = 6
    /** 单轮时间预算：不得超过常驻任务持有的执行唤醒锁时长 */
    private const val ROUND_BUDGET_MS = 8 * 60 * 1000L
    /** 本轮超时后延后多久继续 */
    private const val ROUND_RESUME_DELAY_MS = 2 * 60 * 1000L
    private const val TOTAL_FALLBACK = 150
    /** 每章模拟阅读节奏的等待区间 */
    private const val MIN_CHAPTER_SLEEP_MS = 400
    private const val MAX_CHAPTER_SLEEP_MS = 1200
    /** 上报的阅读时长区间（秒） */
    private const val MIN_REPORT_SECONDS = 333
    private const val MAX_REPORT_SECONDS = 1000

    private val RANDOM = Random()

    private enum class BookOutcome {
        /** 当日能量已满 */
        FULL,

        /** 这本书读不出能量或已读完，换下一本 */
        DONE_WITH_BOOK,

        /** 本轮时间预算耗尽，稍后继续 */
        BUDGET_OUT,
    }

    fun run(): TaskFlowActionResult {
        TaskCommon.update()
        if (TaskCommon.IS_ENERGY_TIME) {
            val spec = BaseModel.energyTime.getTriggerSpec()
            return TaskFlowActionResult.defer(
                DeferredReason.TIME_WINDOW,
                message = "只收能量时间内保留阅读进度，窗口结束后执行",
                deferredUntil = TimeTriggerEvaluator.nextTriggerAt(
                    spec.copy(allowWindows = listOf(TimeWindow(0, 86_400)), blockWindows = spec.allowWindows),
                ),
            )
        }
        val identity = RpcDailyCircuit.captureIdentity()
        val store = requireNotNull(UserDataStoreManager.getInstance(identity.userId))
        val state = store.get(STATE_KEY, String::class.java)?.let(::JSONObject) ?: JSONObject()
        val finished = store.get(FINISHED_KEY, String::class.java)?.let(::JSONObject) ?: JSONObject()

        // 今日已达上限：直接跳过，不再重复阅读
        if (Status.hasFlagToday(StatusFlags.FLAG_ANTFOREST_READ_DONE)) {
            val doneCount = state.optInt(DONE_COUNT_KEY, 0)
            val desc = if (doneCount > 0) {
                "本日已执行无纸化阅读 $doneCount 次，已达上限，跳过执行"
            } else {
                "本日无纸化阅读已达上限，跳过执行"
            }
            Log.forest("无纸阅读📖$desc")
            PersistentScheduleRegistry.removeByDedupeKey(ApplicationHook.appContext, "forest_read_${identity.userId}")
            return TaskFlowActionResult.success(progressChanged = false)
        }

        fun saveState() {
            check(RpcDailyCircuit.isCurrent(identity)) { "无纸阅读账号会话已变化" }
            store.put(STATE_KEY, state.toString(), requirePersistence = true)
        }

        fun saveFinished() {
            check(RpcDailyCircuit.isCurrent(identity)) { "无纸阅读账号会话已变化" }
            store.put(FINISHED_KEY, finished.toString(), requirePersistence = true)
        }

        fun isFatal(t: Throwable): Boolean =
            t is kotlinx.coroutines.CancellationException || t is InterruptedException ||
                Thread.currentThread().isInterrupted || ApplicationHookConstants.isOffline() ||
                !RpcDailyCircuit.isCurrent(identity)

        try {
            val client = ForestReadRpcCall(state.optString("token"))
            if (client.token.isBlank()) {
                client.token = client.login()
                state.put("token", client.token)
                saveState()
            }
            // 旧版把逐章游标存在 state 里，这里清掉，避免残留字段干扰
            state.remove("chapter")
            state.remove("bookId")
            state.remove("nextChapterId")

            val roundStart = System.currentTimeMillis()
            var totalEnergy = 0
            var lastCurrent = 0
            val triedBooks = linkedSetOf<String>()

            // 书城首页较大且慢：优先取实时，失败时退回上次缓存的目录
            var catalog: JSONArray? = null
            try {
                catalog = client.index().takeIf { it.length() > 0 }
            } catch (t: Throwable) {
                if (isFatal(t)) throw t
                Log.record(TAG, "书城首页获取失败，尝试使用缓存目录: ${t.message}")
            }
            if (catalog == null) catalog = state.optJSONArray("catalog")
            if (catalog != null && catalog.length() > 0) {
                state.put("catalog", catalog)
                saveState()
            }
            if (catalog == null || catalog.length() == 0) {
                Log.forest("无纸阅读📖书城暂无可用书籍，结束本次阅读")
                return TaskFlowActionResult.success(progressChanged = false)
            }
            val catalogSnapshot = catalog
            Log.forest("无纸阅读📖开始多本连读，目标累计满服务端当日上限")

            fun pickFreeBook(): JSONObject? {
                for (i in 0 until catalogSnapshot.length()) {
                    val block = catalogSnapshot.optJSONObject(i)?.optJSONArray("block_resource") ?: continue
                    for (j in 0 until block.length()) {
                        val candidate = block.optJSONObject(j) ?: continue
                        val id = candidate.optString("book_id")
                        if (id.isBlank() || triedBooks.contains(id) || finished.has(id)) continue
                        if (candidate.optString("price").toBigDecimalOrNull()?.signum() == 0) return candidate
                    }
                }
                return null
            }

            /** 查询服务端累计进度 current/total；超时重试一次，仍失败返回 null（保持上次基线） */
            fun readProgress(): Pair<Int, Int>? {
                repeat(2) { attempt ->
                    try {
                        val data = client.energy()
                        val current = data.optInt("current", -1)
                        val total = data.optInt("total", TOTAL_FALLBACK)
                        if (current < 0 || total <= 0) return null
                        return current to total
                    } catch (t: Throwable) {
                        if (isFatal(t)) throw t
                        if (attempt == 0) TimeUtil.sleepCompat(1000L)
                    }
                }
                return null
            }

            /** 逐章读完一本书；返回满额 / 换书 / 预算耗尽 */
            fun readBook(bookId: String, bookName: String): BookOutcome {
                var chapter = try {
                    client.chapter(bookId, "")
                } catch (t: Throwable) {
                    if (isFatal(t)) throw t
                    Log.record(TAG, "[$bookName]取章节失败，跳过此书: ${t.message}")
                    return BookOutcome.DONE_WITH_BOOK
                }
                var lastEnergy = -1
                var noGainChapters = 0
                var noDataChapters = 0
                var reportedSinceCheck = 0
                var nearFull = false
                while (true) {
                    if (System.currentTimeMillis() - roundStart > ROUND_BUDGET_MS) return BookOutcome.BUDGET_OUT
                    val chapterId = chapter.optString("id")
                    if (chapterId.isBlank()) return BookOutcome.DONE_WITH_BOOK
                    val rawNext = chapter.optString("next_id")
                    val nextId = if (rawNext == "null") "" else rawNext
                    val chapterName = chapter.optString("name", chapterId)

                    // 首章先确认当日是否已满额、此书是否还能拿到能量
                    if (lastEnergy < 0) {
                        val progress = readProgress()
                        if (progress == null) {
                            Log.record(TAG, "[$bookName]初始进度查询失败，跳过此书")
                            return BookOutcome.DONE_WITH_BOOK
                        }
                        lastCurrent = progress.first
                        if (progress.first >= progress.second) return BookOutcome.FULL
                        lastEnergy = progress.first
                        nearFull = isNearFull(progress.first, progress.second)
                    }

                    // 模拟阅读节奏：每章只等 400~1200ms
                    TimeUtil.sleepCompat(
                        (RANDOM.nextInt(MAX_CHAPTER_SLEEP_MS - MIN_CHAPTER_SLEEP_MS + 1) + MIN_CHAPTER_SLEEP_MS).toLong(),
                    )

                    // 上报阅读时长：区间内随机，服务端按时长结算能量
                    val reportSeconds =
                        (RANDOM.nextInt(MAX_REPORT_SECONDS - MIN_REPORT_SECONDS + 1) + MIN_REPORT_SECONDS).toLong()
                    try {
                        client.report(bookId, chapterId, reportSeconds)
                        Log.record(TAG, "[$bookName]${chapterName} 阅读上报 ${reportSeconds}s")
                    } catch (t: Throwable) {
                        if (isFatal(t)) throw t
                        Log.record(TAG, "[$bookName]阅读时长上报失败，继续下一章: ${t.message}")
                    }
                    try {
                        client.recent(bookId, chapterId, chapterName)
                    } catch (t: Throwable) {
                        if (isFatal(t)) throw t
                    }
                    reportedSinceCheck++

                    // 平时每 5 章查一次进度，临近满额改为每章查
                    val interval = if (nearFull) 1 else CHECK_EVERY_CHAPTERS
                    if (reportedSinceCheck >= interval) {
                        val progress = readProgress()
                        if (progress == null) {
                            noDataChapters += interval
                            Log.record(TAG, "[$bookName]进度查询失败，继续阅读下一章（能量累计到下次记录）")
                            if (noDataChapters >= NO_DATA_CHAPTER_LIMIT) {
                                Log.record(TAG, "[$bookName]连续 $noDataChapters 章进度查询失败，网络异常，跳过")
                                return BookOutcome.DONE_WITH_BOOK
                            }
                        } else {
                            noDataChapters = 0
                            val gain = progress.first - lastEnergy
                            lastCurrent = progress.first
                            lastEnergy = progress.first
                            nearFull = isNearFull(progress.first, progress.second)
                            if (gain > 0) {
                                totalEnergy += gain
                                noGainChapters = 0
                                Log.i(TAG, "[$bookName]进度 ${progress.first}/${progress.second} 获得能量 ${gain}g")
                            } else {
                                noGainChapters += interval
                                Log.record(TAG, "[$bookName]进度同步 ${progress.first}/${progress.second}")
                            }
                            if (progress.first >= progress.second) return BookOutcome.FULL
                            if (noGainChapters >= NO_GAIN_CHAPTER_LIMIT) {
                                Log.record(TAG, "[$bookName]连续 $noGainChapters 章无能量增加，可能达到此书上限，换下一本")
                                return BookOutcome.DONE_WITH_BOOK
                            }
                        }
                        reportedSinceCheck = 0
                    }

                    if (nextId.isBlank() || nextId == "0") {
                        if (!finished.has(bookId)) {
                            finished.put(bookId, bookName)
                            saveFinished()
                        }
                        Log.record(TAG, "[$bookName]已读完，自动换下一本")
                        return BookOutcome.DONE_WITH_BOOK
                    }
                    chapter = try {
                        client.chapter(bookId, nextId)
                    } catch (t: Throwable) {
                        if (isFatal(t)) throw t
                        Log.record(TAG, "[$bookName]翻页失败，换下一本: ${t.message}")
                        return BookOutcome.DONE_WITH_BOOK
                    }
                }
            }

            while (true) {
                if (System.currentTimeMillis() - roundStart > ROUND_BUDGET_MS) {
                    Log.record(TAG, "本轮阅读已超过 ${ROUND_BUDGET_MS / 60000} 分钟，稍后继续")
                    return TaskFlowActionResult.defer(
                        DeferredReason.TIME_WINDOW,
                        message = "无纸阅读本轮超时，稍后继续",
                        deferredUntil = System.currentTimeMillis() + ROUND_RESUME_DELAY_MS,
                    )
                }
                val book = pickFreeBook()
                if (book == null) {
                    val suffix = if (totalEnergy > 0) "，本次共获得能量 ${totalEnergy}g" else ""
                    Log.forest("无纸阅读📖已无更多未读免费书籍$suffix")
                    return TaskFlowActionResult.success(progressChanged = totalEnergy > 0)
                }
                val bookId = book.optString("book_id")
                val bookName = book.optString("name", bookId)
                triedBooks.add(bookId)
                when (readBook(bookId, bookName)) {
                    BookOutcome.FULL -> {
                        state.put(DONE_COUNT_KEY, lastCurrent)
                        saveState()
                        Status.setFlagToday(StatusFlags.FLAG_ANTFOREST_READ_DONE)
                        PersistentScheduleRegistry.removeByDedupeKey(
                            ApplicationHook.appContext, "forest_read_${identity.userId}",
                        )
                        Log.forest(
                            "无纸阅读📖本日已执行无纸化阅读 $lastCurrent 次，已达上限，本次共获得能量 ${totalEnergy}g",
                        )
                        return TaskFlowActionResult.success()
                    }

                    BookOutcome.BUDGET_OUT -> {
                        Log.record(TAG, "本轮阅读已超过 ${ROUND_BUDGET_MS / 60000} 分钟，稍后继续")
                        return TaskFlowActionResult.defer(
                            DeferredReason.TIME_WINDOW,
                            message = "无纸阅读本轮超时，稍后继续",
                            deferredUntil = System.currentTimeMillis() + ROUND_RESUME_DELAY_MS,
                        )
                    }

                    BookOutcome.DONE_WITH_BOOK -> {
                        // 换下一本，稍作停顿避免连续请求
                        TimeUtil.sleepCompat(1000L)
                    }
                }
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException || t is InterruptedException ||
                Thread.currentThread().isInterrupted || ApplicationHookConstants.isOffline() ||
                !RpcDailyCircuit.isCurrent(identity)
            ) {
                throw t
            }
            if (t is HttpRetryException && t.responseCode() == 401) {
                state.remove("token")
            }
            try {
                saveState()
            } catch (ignored: Throwable) {
                // 会话已变化时不再写盘
            }
            Log.printStackTrace("ForestRead", "无纸阅读失败，本次执行结束", t)
            PersistentScheduleRegistry.removeByDedupeKey(ApplicationHook.appContext, "forest_read_${identity.userId}")
            val type = if (t is IOException && t !is HttpRetryException) {
                TaskRpcFailureType.RETRYABLE_RPC
            } else {
                TaskRpcFailureType.UNKNOWN_NEEDS_REVIEW
            }
            return TaskFlowActionResult.failure(type, message = t.message.orEmpty())
        }
    }

    private fun isNearFull(current: Int, total: Int): Boolean = total > 0 && total - current <= NEAR_FULL_MARGIN
}
