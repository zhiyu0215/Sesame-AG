package io.github.aoguai.sesameag.util

/**
 * 风控日志的「谁触发的」定位器。
 *
 * 与 `ResChecker` 内部的栈处理保持一致：只保留本项目包内的帧、最多 4 层，
 * 并过滤掉日志与判定自身的类，避免日志里出现 `Log.write` 这类噪声。
 */
object TaskRiskTrace {

    private const val PROJECT_PACKAGE = "io.github.aoguai.sesameag"
    private const val MAX_DEPTH = 4

    /** 这些类属于「上报链路」本身，作为调用方没有意义。 */
    private val SKIP_MARKERS = arrayOf(
        "TaskRiskTrace",
        "RiskReport",
        "TaskRiskPolicy",
        "ResChecker",
        "RpcOfflineRisk",
        "TaskScope",
        "util.Log",
    )

    /** 只有业务执行链路才有定位价值。 */
    private val KEEP_PREFIXES = arrayOf(
        "$PROJECT_PACKAGE.task",
        "$PROJECT_PACKAGE.hook",
    )

    fun caller(
        stackTrace: Array<StackTraceElement> = Thread.currentThread().stackTrace,
        maxDepth: Int = MAX_DEPTH,
    ): String {
        val builder = StringBuilder()
        var count = 0
        for (element in stackTrace) {
            val className = element.className
            if (!className.startsWith(PROJECT_PACKAGE)) continue
            if (SKIP_MARKERS.any { className.contains(it) }) continue
            if (KEEP_PREFIXES.none { className.startsWith(it) }) continue
            if (count > 0) builder.append(" <- ")
            builder
                .append(className.substring(PROJECT_PACKAGE.length + 1))
                .append('.')
                .append(element.methodName)
                .append(':')
                .append(element.lineNumber)
            count++
            if (count >= maxDepth) break
        }
        return if (builder.isEmpty()) RiskReport.UNKNOWN else builder.toString()
    }
}
