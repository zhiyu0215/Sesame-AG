package io.github.aoguai.sesameag.util

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 本轮因风控被跳过的小任务统计。
 *
 * 只活在内存里、每轮开始清空：跳过的任务不落盘，下一轮仍会重新尝试，
 * 这里的数字只用于在执行摘要里说明「遇到风控，但没有中断整个任务」。
 */
object RiskSkipTally {
    private val entries = ConcurrentHashMap<String, Int>()
    private val total = AtomicInteger(0)

    /** 跳过一条具体任务；[kind] 是风控类型文案（业务限流 / 风控拦截 / 验证码等）。 */
    fun record(module: String, item: String, kind: String) {
        val key = buildString {
            append(module.ifBlank { "<unknown>" })
            append(" · ")
            append(item.ifBlank { "<unknown>" })
            if (kind.isNotBlank()) {
                append("（")
                append(kind)
                append("）")
            }
        }
        entries.merge(key, 1) { previous, one -> previous + one }
        total.incrementAndGet()
    }

    fun reset() {
        entries.clear()
        total.set(0)
    }

    val count: Int
        get() = total.get()

    /** 供摘要输出的明细：`模块 · 任务（类型）×次数`，用分号连接。 */
    fun detail(): String = entries.entries
        .sortedByDescending { it.value }
        .joinToString("；") { "${it.key}×${it.value}" }
}
