package io.github.aoguai.sesameag.util

/**
 * 版本号比较：按点分段逐段比数字，段数不同时缺的一段按 0 处理。
 *
 * 我们的版本号是「上游三段 + 自建小版本」，例如 `0.2.9.1`；上游 tag 也可能是 `0.2.9` 三段形式，
 * 旧版 Release 还带过 `-20261222` 这类日期后缀，所以不能按字符串比，也不能假设段数相同。
 * 非数字尾巴一律截断，避免把日期、`-beta` 之类当成版本号参与比较。
 */
object VersionComparator {

    /**
     * @return 负数表示 [left] 更旧，0 表示相同，正数表示 [left] 更新。
     */
    @JvmStatic
    fun compare(
        left: String,
        right: String,
    ): Int {
        val a = segments(left)
        val b = segments(right)
        val size = maxOf(a.size, b.size)
        for (index in 0 until size) {
            val l = a.getOrElse(index) { 0L }
            val r = b.getOrElse(index) { 0L }
            if (l != r) return if (l > r) 1 else -1
        }
        return 0
    }

    /** 解析不出任何数字段时返回空列表，调用方据此退回其它判断。 */
    private fun segments(raw: String): List<Long> =
        raw.trim()
            .removePrefix("v")
            .substringBefore('-')
            .split('.')
            .mapNotNull { part ->
                part.trim().takeWhile { it.isDigit() }.takeIf { it.isNotEmpty() }?.toLongOrNull()
            }
}
