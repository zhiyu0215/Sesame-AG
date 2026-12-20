package io.github.aoguai.sesameag.hook.captcha

import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 拼图位移主匹配器：边界图 + 归一化互相关 + 高斯聚类峰值 + 像素级细化。
 *
 * 逐行等价移植自 Sesame-GR 的 `PuzzleSliderMatcherCore`，参考分辨率、搜索带宽、
 * 采样步长、置信度阈值与梯度算子全部保持原值；调整这些常数会直接改变命中率。
 */
internal object CaptchaSliderMatcherCore {
    private const val REFERENCE_WIDTH = 1264
    private const val REFERENCE_HEIGHT = 2780
    private const val TEMPLATE_SIZE = 180
    private const val SOURCE_LEFT = 166
    private const val SOURCE_TOP_FROM_SLIDER = -707
    private const val SOURCE_BOTTOM_FROM_SLIDER = -287

    /** 源拼图块所在左侧条带的宽度，占图片宽度比例。 */
    private const val PIECE_STRIP_WIDTH_RATIO = 0.17f

    /** 源拼图块纵向搜索带相对滑块按钮的偏移（参考坐标，随高度缩放）。 */
    private const val PIECE_BAND_TOP_FROM_SLIDER = -1000
    private const val PIECE_BAND_BOTTOM_FROM_SLIDER = -100
    private const val SEARCH_MIN_REFERENCE = 250
    private const val INITIAL_SEARCH_TRAVEL_REFERENCE = 720
    private const val ROI_TRAVEL_REFERENCE = 800
    private const val MIN_BEST_SCORE = 0.16f

    /** 读取指定矩形区域的像素（ARGB），由 Hook 层用 `Bitmap.getPixels` 实现。 */
    fun interface PixelReader {
        fun read(left: Int, top: Int, width: Int, height: Int, pixels: IntArray)
    }

    /** 源拼图块在截图中的包围盒（绝对坐标）。 */
    class Piece(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        fun width(): Int = right - left + 1
        fun height(): Int = bottom - top + 1
    }

    /** 运行期主流程：先做有界纹理共识，再用剩余预算跑边界相关。 */
    fun estimateOptimized(
        width: Int,
        height: Int,
        sliderY: Float,
        screenTop: Int,
        reader: PixelReader?,
        timeoutMs: Long,
        sourceLeft: Int,
    ): Result {
        val started = System.nanoTime()
        if (timeoutMs <= 0) return Result.failure("matching timed out", 0)
        // 先用深色轮廓定位源拼图块：纵向位置随机，固定条带会裁掉高处的块。
        val piece = detectPiece(width, height, sliderY, screenTop, reader, sourceLeft)
        val texture = CaptchaTextureMatcherCore.estimate(
            width, height, sliderY, screenTop, reader, min(1200L, timeoutMs / 2), sourceLeft, piece,
        )
        var used = elapsedMs(started)
        if (used >= timeoutMs || Thread.currentThread().isInterrupted) {
            return Result.failure("matching timed out", used)
        }
        var result: Result? = texture
        if (result == null) {
            // 雾面/纯色块纹理不足时，退回几何兜底：同形状灰色阴影的中心差。
            result = estimateShadow(width, height, sliderY, screenTop, reader, max(0L, timeoutMs - used), sourceLeft, piece)
        }
        if (result == null) {
            result = estimate(width, height, sliderY, screenTop, reader, timeoutMs - used, sourceLeft, piece)
        }
        // 后续分支都在 lambda 里回填结果，闭包捕获会让可空变量失去智能转换，这里转成非空局部量。
        var current: Result = result ?: Result.failure("matching failed", elapsedMs(started))
        var remaining = timeoutMs - elapsedMs(started)
        if (!current.success && remaining > 0 && !Thread.currentThread().isInterrupted) {
            CaptchaTextureMatcherCore.estimateCompact(
                width, height, sliderY, screenTop, reader, remaining, sourceLeft, piece,
            )?.let { current = it }
        }
        remaining = timeoutMs - elapsedMs(started)
        if (!current.success && remaining > 0 && !Thread.currentThread().isInterrupted) {
            CaptchaTextureMatcherCore.estimateNarrow(
                width, height, sliderY, screenTop, reader, remaining, sourceLeft, piece,
            )?.let { current = it }
        }
        remaining = timeoutMs - elapsedMs(started)
        if (!current.success && remaining > 0 && !Thread.currentThread().isInterrupted) {
            CaptchaTextureMatcherCore.estimateLocalized(
                width, height, sliderY, screenTop, reader, remaining, sourceLeft, piece,
            )?.let { current = it }
        }
        remaining = timeoutMs - elapsedMs(started)
        if (!current.success && remaining > 0 && current.error.startsWith("ambiguous image match")) {
            CaptchaOccludedContourMatcher.estimate(
                width, height, sliderY, screenTop, reader, remaining, sourceLeft,
            )?.let { current = it }
        }
        val elapsed = elapsedMs(started)
        if (elapsed >= timeoutMs) return Result.failure("matching timed out", elapsed)
        if (!current.success) return Result.failure(current.error, elapsed)
        return Result.success(
            current.displacement, current.peak, current.bestScore, current.method,
            current.searchTravel, elapsed, current.sourceLeft, current.sourceTop,
            current.targetLeft, current.targetTop, current.templateWidth, current.templateHeight,
        )
    }

    fun estimate(
        bitmapWidth: Int,
        bitmapHeight: Int,
        sliderScreenY: Float,
        bitmapScreenTop: Int,
        pixelReader: PixelReader?,
        timeoutMs: Long,
    ): Result = estimate(bitmapWidth, bitmapHeight, sliderScreenY, bitmapScreenTop, pixelReader, timeoutMs, -1)

    /**
     * 用调用方给出的源 X 估计位移（当前布局能可靠定位滑块时使用）。
     * 传负数表示沿用标定值。
     */
    fun estimate(
        bitmapWidth: Int,
        bitmapHeight: Int,
        sliderScreenY: Float,
        bitmapScreenTop: Int,
        pixelReader: PixelReader?,
        timeoutMs: Long,
        sourceLeftOverride: Int,
    ): Result = estimate(bitmapWidth, bitmapHeight, sliderScreenY, bitmapScreenTop, pixelReader, timeoutMs, sourceLeftOverride, null)

    private fun estimate(
        bitmapWidth: Int,
        bitmapHeight: Int,
        sliderScreenY: Float,
        bitmapScreenTop: Int,
        pixelReader: PixelReader?,
        timeoutMs: Long,
        sourceLeftOverride: Int,
        piece: Piece?,
    ): Result {
        val started = System.nanoTime()
        val initial = estimateRange(
            bitmapWidth, bitmapHeight, sliderScreenY, bitmapScreenTop,
            pixelReader, timeoutMs, sourceLeftOverride, piece, false,
        )
        val boundary = (INITIAL_SEARCH_TRAVEL_REFERENCE * bitmapWidth / REFERENCE_WIDTH.toFloat()).roundToInt()
        if ((initial.success && initial.displacement < boundary - 2) ||
            initial.error == "matching timed out"
        ) {
            return initial
        }
        val remainingMs = timeoutMs - elapsedMs(started)
        if (remainingMs <= 0) return Result.failure("matching timed out", elapsedMs(started))
        val extended = estimateRange(
            bitmapWidth, bitmapHeight, sliderScreenY, bitmapScreenTop,
            pixelReader, remainingMs, sourceLeftOverride, piece, true,
        )
        val outerBoundary = (ROI_TRAVEL_REFERENCE * bitmapWidth / REFERENCE_WIDTH.toFloat()).roundToInt()
        if (extended.success && extended.displacement < outerBoundary - 2) {
            return Result.success(
                extended.displacement, extended.peak, extended.bestScore,
                extended.method + "-extended-range", extended.searchTravel, elapsedMs(started),
                extended.sourceLeft, extended.sourceTop, extended.targetLeft, extended.targetTop,
                extended.templateWidth, extended.templateHeight,
            )
        }
        if (extended.error == "matching timed out") return Result.failure("matching timed out", elapsedMs(started))
        return Result.failure(
            if (initial.success) "ambiguous match at search boundary" else initial.error,
            elapsedMs(started),
        )
    }

    private fun estimateRange(
        bitmapWidth: Int,
        bitmapHeight: Int,
        sliderScreenY: Float,
        bitmapScreenTop: Int,
        pixelReader: PixelReader?,
        timeoutMs: Long,
        sourceLeftOverride: Int,
        piece: Piece?,
        extendedRange: Boolean,
    ): Result {
        val startedNanos = System.nanoTime()
        val deadlineNanos = if (timeoutMs <= 0L) startedNanos else startedNanos + timeoutMs * 1_000_000L
        if (bitmapWidth <= 0 || bitmapHeight <= 0 || pixelReader == null) {
            return Result.failure("invalid image", elapsedMs(startedNanos))
        }
        if (timedOut(deadlineNanos)) return Result.failure("matching timed out", elapsedMs(startedNanos))

        val scaleX = bitmapWidth / REFERENCE_WIDTH.toFloat()
        val scaleY = bitmapHeight / REFERENCE_HEIGHT.toFloat()
        val sliderY = (sliderScreenY - bitmapScreenTop).roundToInt()
        var sourceLeft = if (sourceLeftOverride >= 0) sourceLeftOverride else (SOURCE_LEFT * scaleX).roundToInt()
        var templateWidth = max(72, (TEMPLATE_SIZE * scaleX).roundToInt())
        // 模板按宽度比例取正方形，不再用高度比例（会在 720x1039 上压成 72px 高）。
        var templateHeight = max(72, (TEMPLATE_SIZE * scaleX).roundToInt())
        var sourceTop = sliderY + (SOURCE_TOP_FROM_SLIDER * scaleY).roundToInt()
        var sourceBottom = sliderY + (SOURCE_BOTTOM_FROM_SLIDER * scaleY).roundToInt()
        if (piece != null) {
            sourceLeft = piece.left
            templateWidth = max(48, piece.width())
            templateHeight = max(48, piece.height())
            sourceTop = piece.top
            sourceBottom = piece.bottom
        }
        val maxDx = ((if (extendedRange) ROI_TRAVEL_REFERENCE else INITIAL_SEARCH_TRAVEL_REFERENCE) * scaleX).roundToInt()
        var minDx = max(templateWidth + sampleGuard(scaleX), (SEARCH_MIN_REFERENCE * scaleX).roundToInt())
        if (extendedRange) {
            minDx = max(minDx, ((INITIAL_SEARCH_TRAVEL_REFERENCE - 16) * scaleX).roundToInt())
        }

        val roiLeft = max(1, sourceLeft - 2)
        val roiTop = max(1, sourceTop - (34 * scaleY).roundToInt())
        val roiMaxDx = (ROI_TRAVEL_REFERENCE * scaleX).roundToInt()
        val roiRight = min(bitmapWidth - 1, sourceLeft + templateWidth + roiMaxDx + 2)
        val roiBottom = min(bitmapHeight - 1, sourceBottom + templateHeight + (34 * scaleY).roundToInt())
        if (roiRight - roiLeft < templateWidth + roiMaxDx || roiBottom - roiTop < templateHeight) {
            return Result.failure("captcha image region is outside snapshot bounds", elapsedMs(startedNanos))
        }

        val edgeWidth = roiRight - roiLeft
        val edgeHeight = roiBottom - roiTop
        val pixels = IntArray(edgeWidth * edgeHeight)
        try {
            pixelReader.read(roiLeft, roiTop, edgeWidth, edgeHeight, pixels)
        } catch (throwable: Throwable) {
            return Result.failure(
                "pixel extraction failed: " + throwable.javaClass.simpleName,
                elapsedMs(startedNanos),
            )
        }
        if (timedOut(deadlineNanos)) return Result.failure("matching timed out", elapsedMs(startedNanos))

        val rawEdges = buildEdgeMap(pixels, edgeWidth, edgeHeight)
        val borderRows = removeFullWidthEdges(rawEdges, edgeWidth, edgeHeight)
        val edges = spreadEdges(rawEdges, edgeWidth, edgeHeight)
        val sampleStepX = max(3, (4 * scaleX).roundToInt())
        val sampleStepY = max(3, (4 * scaleY).roundToInt())
        val sourceStep = max(sampleStepY, (10 * scaleY).roundToInt())
        val dxStep = max(2, (4 * scaleX).roundToInt())
        val dyLimit = max(sampleStepY, (30 * scaleY).roundToInt())

        val candidates = ArrayList<Candidate>()
        var absoluteSourceY = sourceTop
        while (absoluteSourceY <= sourceBottom) {
            if (timedOut(deadlineNanos)) return Result.failure("matching timed out", elapsedMs(startedNanos))
            val localSourceX = sourceLeft - roiLeft
            val localSourceY = absoluteSourceY - roiTop
            if (crossesBorder(borderRows, localSourceY, templateHeight)) {
                absoluteSourceY += sourceStep
                continue
            }
            var bestForRow: Candidate? = null
            var dx = minDx
            while (dx <= maxDx) {
                if (timedOut(deadlineNanos)) return Result.failure("matching timed out", elapsedMs(startedNanos))
                var dy = -dyLimit
                while (dy <= dyLimit) {
                    if (!crossesBorder(borderRows, localSourceY + dy, templateHeight)) {
                        val score = normalizedCorrelation(
                            edges, edgeWidth, edgeHeight,
                            localSourceX, localSourceY,
                            localSourceX + dx, localSourceY + dy,
                            templateWidth, templateHeight, sampleStepX, sampleStepY,
                        )
                        if (!extendedRange || isReliableCandidate(score, dy, scaleY)) {
                            if (bestForRow == null || score > bestForRow!!.score) {
                                bestForRow = Candidate(score, dx, absoluteSourceY, absoluteSourceY + dy)
                            }
                        }
                    }
                    dy += sampleStepY
                }
                dx += dxStep
            }
            bestForRow?.let { candidates.add(it) }
            absoluteSourceY += sourceStep
        }
        if (candidates.isEmpty()) return Result.failure("no displacement candidates", elapsedMs(startedNanos))

        var best = candidates[0]
        for (candidate in candidates) if (candidate.score > best.score) best = candidate
        var peak = minDx
        var peakScore = Double.NEGATIVE_INFINITY
        val sigma = max(1.0, 25.0 * scaleX)
        var point = minDx
        while (point <= maxDx) {
            if (timedOut(deadlineNanos)) return Result.failure("matching timed out", elapsedMs(startedNanos))
            var clusterScore = 0.0
            for (candidate in candidates) {
                // 聚类时忽略弱纹理巧合（工具栏/背景边缘）：验证轮廓必须以有意义的置信度重复出现。
                val weight = max(0.0, candidate.score - 0.22).toDouble()
                val distance = (candidate.displacement - point) / sigma
                clusterScore += weight * exp(-(distance * distance) / 2.0)
            }
            if (clusterScore > peakScore) {
                peakScore = clusterScore
                peak = point
            }
            point++
        }

        val nearLimit = max(1, (35 * scaleX).roundToInt())
        var displacement: Int
        var method: String
        if (best.score >= 0.52f && abs(best.displacement - peak) <= nearLimit) {
            displacement = best.displacement
            method = "strong-best"
        } else {
            // 均值可能落在两个独立匹配之间、且超出任何有用候选的细化半径：
            // 用获胜簇支持的真实候选来启动细化。
            var clusterBest: Candidate? = null
            for (candidate in candidates) {
                if (abs(candidate.displacement - peak) <= nearLimit && candidate.score > 0f) {
                    if (clusterBest == null || candidate.score > clusterBest!!.score) clusterBest = candidate
                }
            }
            if (clusterBest == null) return Result.failure("no candidates around cluster peak", elapsedMs(startedNanos))
            best = clusterBest
            displacement = clusterBest.displacement
            method = "cluster-best"
        }

        if (best.score < MIN_BEST_SCORE) {
            return Result.failure(String.format(Locale.ROOT, "low confidence %.4f", best.score), elapsedMs(startedNanos))
        }
        if (displacement < minDx || displacement > maxDx) {
            return Result.failure("displacement outside calibrated range: $displacement", elapsedMs(startedNanos))
        }
        val refined = refineCandidate(
            edges, borderRows, edgeWidth, edgeHeight,
            sourceLeft - roiLeft, sourceTop, sourceBottom, roiTop,
            displacement, minDx, maxDx, templateWidth, templateHeight,
            sampleStepX, sampleStepY, sourceStep, dxStep, dyLimit,
            extendedRange, scaleY, deadlineNanos,
        )
        if (refined != null) {
            displacement = refined.displacement
            best = refined
            method += "-pixel-refined"
        }
        if (timedOut(deadlineNanos)) return Result.failure("matching timed out", elapsedMs(startedNanos))
        // 弱相关且需要大幅纵向调整的匹配通常命中的是无关景物：不能仅因为照片边框被去掉就放行。
        if (!isReliableCandidate(best.score, best.targetY - best.sourceY, scaleY)) {
            return Result.failure(
                String.format(
                    Locale.ROOT,
                    "ambiguous image match score=%.4f verticalOffset=%d",
                    best.score,
                    best.targetY - best.sourceY,
                ),
                elapsedMs(startedNanos),
            )
        }
        val searchTravel = max(maxDx, roiRight - sourceLeft - templateWidth - 2)
        return Result.success(
            displacement, peak, best.score, method, searchTravel, elapsedMs(startedNanos),
            sourceLeft, best.sourceY, sourceLeft + displacement, best.targetY,
            templateWidth, templateHeight,
        )
    }

    /** 把粗粒度 4px 搜索细化到附近的整数 X 位移。 */
    private fun refineCandidate(
        edges: FloatArray,
        borderRows: BooleanArray,
        width: Int,
        height: Int,
        sourceX: Int,
        sourceTop: Int,
        sourceBottom: Int,
        roiTop: Int,
        coarseDisplacement: Int,
        minDx: Int,
        maxDx: Int,
        templateWidth: Int,
        templateHeight: Int,
        sampleStepX: Int,
        sampleStepY: Int,
        sourceStep: Int,
        dxStep: Int,
        dyLimit: Int,
        reliableOnly: Boolean,
        scaleY: Float,
        deadlineNanos: Long,
    ): Candidate? {
        val refineRadius = max(4, dxStep * 2)
        val refineMin = max(minDx, coarseDisplacement - refineRadius)
        val refineMax = min(maxDx, coarseDisplacement + refineRadius)
        var refined: Candidate? = null
        var absoluteSourceY = sourceTop
        while (absoluteSourceY <= sourceBottom) {
            if (timedOut(deadlineNanos)) return refined
            val localSourceY = absoluteSourceY - roiTop
            if (!crossesBorder(borderRows, localSourceY, templateHeight)) {
                var dx = refineMin
                while (dx <= refineMax) {
                    var dy = -dyLimit
                    while (dy <= dyLimit) {
                        if (!crossesBorder(borderRows, localSourceY + dy, templateHeight)) {
                            val score = normalizedCorrelation(
                                edges, width, height,
                                sourceX, localSourceY,
                                sourceX + dx, localSourceY + dy,
                                templateWidth, templateHeight, sampleStepX, sampleStepY,
                            )
                            if (!reliableOnly || isReliableCandidate(score, dy, scaleY)) {
                                if (refined == null || score > refined!!.score) {
                                    refined = Candidate(score, dx, absoluteSourceY, absoluteSourceY + dy)
                                }
                            }
                        }
                        dy += sampleStepY
                    }
                    dx++
                }
            }
            absoluteSourceY += sourceStep
        }
        return refined
    }

    /** 在图片左侧条带里找拼图块的深色轮廓，返回其包围盒；找不到返回 null。 */
    fun detectPiece(
        width: Int,
        height: Int,
        sliderScreenY: Float,
        screenTop: Int,
        reader: PixelReader?,
        sourceLeftHint: Int,
    ): Piece? {
        if (reader == null || width <= 0 || height <= 0) return null
        val scaleX = width / REFERENCE_WIDTH.toFloat()
        val scaleY = height / REFERENCE_HEIGHT.toFloat()
        val sliderY = (sliderScreenY - screenTop).roundToInt()
        val expected = max(40, (TEMPLATE_SIZE * scaleX).roundToInt())
        val stripLeft = max(1, if (sourceLeftHint >= 0) sourceLeftHint else (SOURCE_LEFT * scaleX).roundToInt())
        val stripRight = min(width - 2, stripLeft + (PIECE_STRIP_WIDTH_RATIO * width).roundToInt())
        val bandTop = max(1, sliderY + (PIECE_BAND_TOP_FROM_SLIDER * scaleY).roundToInt())
        val bandBottom = min(height - 2, sliderY + (PIECE_BAND_BOTTOM_FROM_SLIDER * scaleY).roundToInt())
        val w = stripRight - stripLeft + 1
        val h = bandBottom - bandTop + 1
        if (w < expected / 2 || h < expected / 2 || w.toLong() * h > 1_000_000L) return null
        val pixels = IntArray(w * h)
        try {
            reader.read(stripLeft, bandTop, w, h, pixels)
        } catch (_: Throwable) {
            return null
        }
        val dark = BooleanArray(pixels.size)
        for (i in pixels.indices) {
            val c = pixels[i]
            val gray = (77 * ((c ushr 16) and 255) + 150 * ((c ushr 8) and 255) + 29 * (c and 255)) shr 8
            dark[i] = gray < 96
        }
        // 一次膨胀把抗锯齿造成的断线接起来，避免轮廓被拆成多条细弧。
        val linked = BooleanArray(pixels.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                linked[i] = dark[i] ||
                    (x > 0 && dark[i - 1]) || (x + 1 < w && dark[i + 1]) ||
                    (y > 0 && dark[i - w]) || (y + 1 < h && dark[i + w])
            }
        }
        val seen = BooleanArray(pixels.size)
        val queue = IntArray(pixels.size)
        val minW = (expected * 0.55f).roundToInt()
        val maxW = (expected * 1.5f).roundToInt()
        val minH = (expected * 0.55f).roundToInt()
        val maxH = (expected * 1.5f).roundToInt()
        var bestCost = Int.MAX_VALUE
        var best: Piece? = null
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val index = y * w + x
                if (seen[index]) continue
                if (!linked[index]) {
                    seen[index] = true
                    continue
                }
                var head = 0
                var tail = 0
                queue[tail++] = index
                seen[index] = true
                var minX = x
                var maxX = x
                var minY = y
                var maxY = y
                while (head < tail) {
                    val point = queue[head++]
                    val px = point % w
                    val py = point / w
                    minX = min(minX, px)
                    maxX = max(maxX, px)
                    minY = min(minY, py)
                    maxY = max(maxY, py)
                    if (px > 0 && !seen[point - 1] && linked[point - 1]) {
                        seen[point - 1] = true
                        queue[tail++] = point - 1
                    }
                    if (px + 1 < w && !seen[point + 1] && linked[point + 1]) {
                        seen[point + 1] = true
                        queue[tail++] = point + 1
                    }
                    if (py > 0 && !seen[point - w] && linked[point - w]) {
                        seen[point - w] = true
                        queue[tail++] = point - w
                    }
                    if (py + 1 < h && !seen[point + w] && linked[point + w]) {
                        seen[point + w] = true
                        queue[tail++] = point + w
                    }
                }
                val bw = maxX - minX + 1
                val bh = maxY - minY + 1
                if (bw < minW || bw > maxW || bh < minH || bh > maxH) continue
                // 上下不贴边（横向贴左边是拼图块被图片边缘裁掉，属于正常情况）。
                if (minY <= 0 || maxY >= h - 1) continue
                val fill = tail / (bw * bh).toDouble()
                if (fill > 0.5) continue
                val cost = abs(bw - expected) + abs(bh - expected) + minX / 2
                if (cost < bestCost) {
                    bestCost = cost
                    best = Piece(stripLeft + minX, bandTop + minY, stripLeft + maxX, bandTop + maxY)
                }
            }
        }
        return best
    }

    /**
     * 几何兜底：目标缺口是与源块同形状、竖向对齐的灰色阴影。纹理证据不足时直接取两者中心差，
     * 不做像素相关，所以对雾面/纯色拼图块同样有效。置信度不够时返回 null 交给旧分支。
     */
    fun estimateShadow(
        width: Int,
        height: Int,
        sliderScreenY: Float,
        screenTop: Int,
        reader: PixelReader?,
        timeoutMs: Long,
        sourceLeftHint: Int,
        piece: Piece?,
    ): Result? {
        if (piece == null || reader == null || timeoutMs <= 0L) return null
        val started = System.nanoTime()
        val scaleX = width / REFERENCE_WIDTH.toFloat()
        val scaleY = height / REFERENCE_HEIGHT.toFloat()
        val pieceWidth = piece.width()
        val pieceHeight = piece.height()
        if (pieceWidth < 40 || pieceHeight < 40) return null
        val minDx = max(pieceWidth + sampleGuard(scaleX), (SEARCH_MIN_REFERENCE * scaleX).roundToInt())
        val bandMargin = max(3, (10 * scaleY).roundToInt())
        val bandTop = max(1, piece.top - bandMargin)
        val bandBottom = min(height - 2, piece.bottom + bandMargin)
        val searchLeft = max(1, piece.left + minDx - pieceWidth / 2)
        val searchRight = width - 2
        val w = searchRight - searchLeft + 1
        val h = bandBottom - bandTop + 1
        if (w <= pieceWidth || h < pieceHeight || w.toLong() * h > 2_000_000L) return null
        val pixels = IntArray(w * h)
        try {
            reader.read(searchLeft, bandTop, w, h, pixels)
        } catch (_: Throwable) {
            return null
        }
        if (elapsedMs(started) > timeoutMs) return null
        val shadow = BooleanArray(pixels.size)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c ushr 16) and 255
            val g = (c ushr 8) and 255
            val b = c and 255
            val high = max(r, max(g, b))
            val low = min(r, min(g, b))
            val gray = (77 * r + 150 * g + 29 * b) shr 8
            // 灰色阴影：低饱和且不是亮白背景（天空/卡片）。
            shadow[i] = high - low <= 40 && gray <= 205
        }
        val seen = BooleanArray(pixels.size)
        val queue = IntArray(pixels.size)
        val minW = (pieceWidth * 0.7f).roundToInt()
        val maxW = (pieceWidth * 1.35f).roundToInt()
        val minH = (pieceHeight * 0.7f).roundToInt()
        val maxH = (pieceHeight * 1.35f).roundToInt()
        val tolY = max(6, (pieceHeight * 0.18f).roundToInt())
        var bestCost = Int.MAX_VALUE
        var bestLeft = 0
        var bestRight = 0
        for (y in 1 until h - 1) {
            if (elapsedMs(started) > timeoutMs || Thread.currentThread().isInterrupted) return null
            for (x in 1 until w - 1) {
                val index = y * w + x
                if (seen[index]) continue
                if (!shadow[index]) {
                    seen[index] = true
                    continue
                }
                var head = 0
                var tail = 0
                queue[tail++] = index
                seen[index] = true
                var minX = x
                var maxX = x
                var minY = y
                var maxY = y
                while (head < tail) {
                    val point = queue[head++]
                    val px = point % w
                    val py = point / w
                    minX = min(minX, px)
                    maxX = max(maxX, px)
                    minY = min(minY, py)
                    maxY = max(maxY, py)
                    if (px > 0 && !seen[point - 1] && shadow[point - 1]) {
                        seen[point - 1] = true
                        queue[tail++] = point - 1
                    }
                    if (px + 1 < w && !seen[point + 1] && shadow[point + 1]) {
                        seen[point + 1] = true
                        queue[tail++] = point + 1
                    }
                    if (py > 0 && !seen[point - w] && shadow[point - w]) {
                        seen[point - w] = true
                        queue[tail++] = point - w
                    }
                    if (py + 1 < h && !seen[point + w] && shadow[point + w]) {
                        seen[point + w] = true
                        queue[tail++] = point + w
                    }
                }
                val bw = maxX - minX + 1
                val bh = maxY - minY + 1
                if (bw < minW || bw > maxW || bh < minH || bh > maxH) continue
                // 拼图块只做水平滑动，缺口与源块必须竖向对齐。
                if (abs((bandTop + minY) - piece.top) > tolY) continue
                if (minX <= 0 || maxX >= w - 1 || minY <= 0 || maxY >= h - 1) continue
                val fill = tail / (bw * bh).toDouble()
                if (fill < 0.12) continue
                val cost = abs(bw - pieceWidth) + abs(bh - pieceHeight) + abs((bandTop + minY) - piece.top)
                if (cost < bestCost) {
                    bestCost = cost
                    bestLeft = searchLeft + minX
                    bestRight = searchLeft + maxX
                }
            }
        }
        if (bestCost == Int.MAX_VALUE) return null
        val clipped = piece.left <= sourceLeftHint + 2 || piece.left <= (SOURCE_LEFT * scaleX).roundToInt() + 2
        val displacement = if (clipped) {
            bestRight - piece.right
        } else {
            (bestLeft + bestRight) / 2 - (piece.left + piece.right) / 2
        }
        if (displacement < minDx || displacement > (ROI_TRAVEL_REFERENCE * scaleX).roundToInt()) return null
        val travel = (ROI_TRAVEL_REFERENCE * scaleX).roundToInt()
        return Result.success(
            displacement, displacement, 0.85f, "shadow-geometry", travel,
            elapsedMs(started), piece.left, piece.top, piece.left + displacement, piece.top,
            pieceWidth, pieceHeight,
        )
    }

    private fun sampleGuard(scale: Float): Int = max(2, (8 * scale).roundToInt())

    private fun isReliableCandidate(score: Float, verticalOffset: Int, scaleY: Float): Boolean =
        score >= 0.45f || (score >= 0.30f && abs(verticalOffset) <= max(4, (8 * scaleY).roundToInt()))

    private fun buildEdgeMap(pixels: IntArray, width: Int, height: Int): FloatArray {
        val gray = IntArray(pixels.size)
        for (i in pixels.indices) {
            val color = pixels[i]
            val red = (color ushr 16) and 0xff
            val green = (color ushr 8) and 0xff
            val blue = color and 0xff
            gray[i] = (77 * red + 150 * green + 29 * blue) ushr 8
        }
        val edges = FloatArray(pixels.size)
        for (y in 1 until height - 1) {
            val row = y * width
            for (x in 1 until width - 1) {
                val index = row + x
                val gx = -gray[index - width - 1] + gray[index - width + 1] -
                    2 * gray[index - 1] + 2 * gray[index + 1] -
                    gray[index + width - 1] + gray[index + width + 1]
                val gy = -gray[index - width - 1] - 2 * gray[index - width] -
                    gray[index - width + 1] + gray[index + width - 1] +
                    2 * gray[index + width] + gray[index + width + 1]
                edges[index] = sqrt(gx.toDouble() * gx + gy.toDouble() * gy).toFloat()
            }
        }
        return edges
    }

    private fun spreadEdges(edges: FloatArray, width: Int, height: Int): FloatArray {
        val spread = FloatArray(edges.size)
        for (y in 2 until height - 2) {
            val row = y * width
            for (x in 2 until width - 2) {
                var maximum = 0f
                for (offsetY in -2..2) {
                    val offsetRow = row + offsetY * width
                    for (offsetX in -2..2) {
                        maximum = max(maximum, edges[offsetRow + x + offsetX])
                    }
                }
                spread[row + x] = maximum
            }
        }
        return spread
    }

    /** 几乎横跨整个搜索区域的照片边框不携带任何位移信息。 */
    private fun removeFullWidthEdges(edges: FloatArray, width: Int, height: Int): BooleanArray {
        val borderRows = BooleanArray(height)
        for (y in 2 until height - 2) {
            var strong = 0
            for (x in 2 until width - 2) {
                if (edges[y * width + x] >= 160f) strong++
            }
            borderRows[y] = strong >= (width - 4) * 0.75f
        }
        for (y in 2 until height - 2) {
            if (borderRows[y]) {
                for (dy in -2..2) {
                    edges.fill(0f, (y + dy) * width, (y + dy + 1) * width)
                }
            }
        }
        return borderRows
    }

    private fun crossesBorder(borderRows: BooleanArray, top: Int, height: Int): Boolean {
        for (y in max(0, top - 4) until min(borderRows.size, top + height + 4)) {
            if (borderRows[y]) return true
        }
        return false
    }

    private fun normalizedCorrelation(
        edges: FloatArray,
        width: Int,
        height: Int,
        sourceX: Int,
        sourceY: Int,
        targetX: Int,
        targetY: Int,
        templateWidth: Int,
        templateHeight: Int,
        stepX: Int,
        stepY: Int,
    ): Float {
        if (sourceX < 0 || sourceY < 0 || targetX < 0 || targetY < 0 ||
            sourceX + templateWidth >= width || targetX + templateWidth >= width ||
            sourceY + templateHeight >= height || targetY + templateHeight >= height
        ) {
            return -1f
        }
        var sourceSum = 0.0
        var targetSum = 0.0
        var sourceSquareSum = 0.0
        var targetSquareSum = 0.0
        var productSum = 0.0
        var count = 0
        var y = 0
        while (y < templateHeight) {
            val sourceRow = (sourceY + y) * width + sourceX
            val targetRow = (targetY + y) * width + targetX
            var x = 0
            while (x < templateWidth) {
                val source = edges[sourceRow + x]
                val target = edges[targetRow + x]
                sourceSum += source
                targetSum += target
                sourceSquareSum += source * source
                targetSquareSum += target * target
                productSum += source * target
                count++
                x += stepX
            }
            y += stepY
        }
        if (count == 0) return -1f
        val numerator = productSum - (sourceSum * targetSum / count)
        val sourceVariance = sourceSquareSum - (sourceSum * sourceSum / count)
        val targetVariance = targetSquareSum - (targetSum * targetSum / count)
        val denominator = sqrt(max(0.0, sourceVariance * targetVariance))
        return if (denominator <= 1e-6) -1f else (numerator / denominator).toFloat()
    }

    private fun timedOut(deadlineNanos: Long): Boolean =
        Thread.currentThread().isInterrupted || System.nanoTime() >= deadlineNanos

    private fun elapsedMs(startedNanos: Long): Long = (System.nanoTime() - startedNanos) / 1_000_000L

    private class Candidate(
        val score: Float,
        val displacement: Int,
        val sourceY: Int,
        val targetY: Int,
    )

    class Result private constructor(
        val success: Boolean,
        val displacement: Int,
        val peak: Int,
        val bestScore: Float,
        val method: String,
        /** 搜索过的最大图像位移，用作图像坐标的分母。 */
        val searchTravel: Int,
        val elapsedMs: Long,
        val error: String,
        val sourceLeft: Int,
        val sourceTop: Int,
        val targetLeft: Int,
        val targetTop: Int,
        val templateWidth: Int,
        val templateHeight: Int,
    ) {
        companion object {
            fun success(
                displacement: Int,
                peak: Int,
                bestScore: Float,
                method: String,
                searchTravel: Int,
                elapsedMs: Long,
                sourceLeft: Int,
                sourceTop: Int,
                targetLeft: Int,
                targetTop: Int,
                templateWidth: Int,
                templateHeight: Int,
            ): Result = Result(
                true, displacement, peak, bestScore, method, searchTravel, elapsedMs, "",
                sourceLeft, sourceTop, targetLeft, targetTop, templateWidth, templateHeight,
            )

            fun failure(error: String, elapsedMs: Long): Result = Result(
                false, 0, 0, 0f, "", 0, elapsedMs, error,
                -1, -1, -1, -1, 0, 0,
            )
        }
    }
}
