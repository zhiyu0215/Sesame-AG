package io.github.aoguai.sesameag.hook.captcha

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 内部纹理共识匹配：同一个位移必须同时解释两种尺寸的图像块。
 *
 * 逐行等价移植自 Sesame-GR 的 `PuzzleTextureMatcherCore`，其中的像素窗口比例、
 * 积分图高通、峰值间隔与置信度阈值都保持原值，改动会直接影响命中率。
 */
internal object CaptchaTextureMatcherCore {

    private class Candidate(
        var score: Float,
        val dx: Int,
        val dy: Int,
        val cy: Int,
    ) {
        var alternative = -1f
        var anchor = 0
    }

    fun estimate(
        width: Int,
        height: Int,
        sliderScreenY: Float,
        screenTop: Int,
        reader: CaptchaSliderMatcherCore.PixelReader?,
        budgetMs: Long,
        sourceOverride: Int,
        piece: CaptchaSliderMatcherCore.Piece?,
    ): CaptchaSliderMatcherCore.Result? = estimateProfile(
        width, height, sliderScreenY, screenTop, reader, budgetMs, sourceOverride, piece, false, false, false,
    )

    fun estimateCompact(
        width: Int,
        height: Int,
        sliderScreenY: Float,
        screenTop: Int,
        reader: CaptchaSliderMatcherCore.PixelReader?,
        budgetMs: Long,
        sourceOverride: Int,
        piece: CaptchaSliderMatcherCore.Piece?,
    ): CaptchaSliderMatcherCore.Result? = estimateProfile(
        width, height, sliderScreenY, screenTop, reader, budgetMs, sourceOverride, piece, true, false, false,
    )

    fun estimateNarrow(
        width: Int,
        height: Int,
        sliderScreenY: Float,
        screenTop: Int,
        reader: CaptchaSliderMatcherCore.PixelReader?,
        budgetMs: Long,
        sourceOverride: Int,
        piece: CaptchaSliderMatcherCore.Piece?,
    ): CaptchaSliderMatcherCore.Result? = estimateProfile(
        width, height, sliderScreenY, screenTop, reader, budgetMs, sourceOverride, piece, true, true, false,
    )

    fun estimateLocalized(
        width: Int,
        height: Int,
        sliderScreenY: Float,
        screenTop: Int,
        reader: CaptchaSliderMatcherCore.PixelReader?,
        budgetMs: Long,
        sourceOverride: Int,
        piece: CaptchaSliderMatcherCore.Piece?,
    ): CaptchaSliderMatcherCore.Result? = estimateProfile(
        width, height, sliderScreenY, screenTop, reader, budgetMs, sourceOverride, piece, true, true, true,
    )

    private fun estimateProfile(
        width: Int,
        height: Int,
        sliderScreenY: Float,
        screenTop: Int,
        reader: CaptchaSliderMatcherCore.PixelReader?,
        budgetMs: Long,
        sourceOverride: Int,
        piece: CaptchaSliderMatcherCore.Piece?,
        compact: Boolean,
        narrow: Boolean,
        localized: Boolean,
    ): CaptchaSliderMatcherCore.Result? {
        val start = System.nanoTime()
        val deadline = start + budgetMs * 1_000_000L
        if (budgetMs <= 0 || width <= 0 || height <= 0 || reader == null) return null
        val sx = width / 1264f
        val sy = height / 2780f
        var source = if (sourceOverride >= 0) sourceOverride else (166 * sx).roundToInt()
        val sliderY = (sliderScreenY - screenTop).roundToInt()
        // 模板按宽度比例取正方形；按高度比例会在 720x1039 上压成 72px，盖不住整块拼图。
        var tw = max(72, (180 * sx).roundToInt())
        var th = max(72, (180 * sx).roundToInt())
        var top = sliderY + (-707 * sy).roundToInt()
        var bottom = sliderY + (-287 * sy).roundToInt()
        if (piece != null) {
            // 拼图块纵向位置随机，用检测到的包围盒替换固定条带。
            source = piece.left
            tw = max(48, piece.width())
            th = max(48, piece.height())
            top = piece.top
            bottom = piece.bottom
        }
        val left = max(1, source - 2)
        val roiTop = max(1, top - (34 * sy).roundToInt())
        val right = min(width - 1, source + tw + (800 * sx).roundToInt() + 2)
        val roiBottom = min(height - 1, bottom + th + (34 * sy).roundToInt())
        val w = right - left
        val h = roiBottom - roiTop
        if (w <= tw || h <= th || w.toLong() * h > 4_000_000L) return null
        val pixels = IntArray(w * h)
        try {
            reader.read(left, roiTop, w, h, pixels)
        } catch (_: Throwable) {
            return null
        }
        val gray = FloatArray(pixels.size)
        for (i in pixels.indices) {
            val c = pixels[i]
            gray[i] = (77 * ((c ushr 16) and 255) + 150 * ((c ushr 8) and 255) + 29 * (c and 255)) / 256f
        }
        // 积分图盒式高通把纹理从平滑天空/亮度渐变里分离出来。
        val sum = DoubleArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var row = 0.0
            for (x in 0 until w) {
                row += gray[y * w + x]
                sum[(y + 1) * (w + 1) + x + 1] = sum[y * (w + 1) + x + 1] + row
            }
        }
        val radius = max(2, (4 * sx).roundToInt())
        val detail = FloatArray(pixels.size)
        for (y in radius until h - radius) {
            for (x in radius until w - radius) {
                val x0 = x - radius
                val x1 = x + radius + 1
                val y0 = y - radius
                val y1 = y + radius + 1
                val mean = (sum[y1 * (w + 1) + x1] - sum[y0 * (w + 1) + x1] -
                    sum[y1 * (w + 1) + x0] + sum[y0 * (w + 1) + x0]) / ((x1 - x0) * (y1 - y0)).toDouble()
                detail[y * w + x] = gray[y * w + x] - mean.toFloat()
            }
        }
        // 细叶/细茎可能比紧凑块还窄，但峰值间隔与多锚点置信度要求保持不变。
        val small = max(16, ((if (narrow) 16 else if (compact) 24 else 40) * sx).roundToInt())
        val large = max(24, ((if (narrow) 28 else if (compact) 40 else 64) * sx).roundToInt())
        val minOffset = max(large + 8, (250 * sx).roundToInt())
        val step = max(2, (3 * sx).roundToInt())
        val yStep = max(3, (5 * sy).roundToInt())
        val dyLimit = max(2, ((if (narrow) 6 else 4) * sy).roundToInt())
        val candidates = ArrayList<Candidate>()
        val anchors = when {
            localized -> intArrayOf(
                tw / 6, tw / 4, tw / 3, tw * 5 / 12, tw / 2,
                tw * 7 / 12, tw * 2 / 3, tw * 3 / 4, tw * 5 / 6,
            )
            compact -> intArrayOf(tw / 4, tw / 3, tw / 2, tw * 2 / 3, tw * 3 / 4)
            else -> intArrayOf(tw / 2)
        }
        for (anchor in anchors) {
            val cx = source - left + anchor
            val maxOffset = min((800 * sx).roundToInt(), w - cx - large / 2 - radius - 1)
            var cy = max(large / 2 + radius, top - roiTop + 30)
            val cyEnd = min(h - large / 2 - radius, bottom - roiTop + th / 2)
            while (cy < cyEnd) {
                if (System.nanoTime() >= deadline || Thread.currentThread().isInterrupted) return null
                var a = search(gray, detail, w, h, cx, cy, small, minOffset, maxOffset, step, dyLimit, 3, deadline)
                if (a == null || a.score < .52f) {
                    cy += yStep
                    continue
                }
                var b = search(gray, detail, w, h, cx, cy, large, minOffset, maxOffset, step, dyLimit, 3, deadline)
                if (b == null || b.score < .52f || abs(a.dx - b.dx) > max(5, step * 2)) {
                    cy += yStep
                    continue
                }
                // 相邻行可能都选中周期纹理里的同一个峰：紧凑模式要求两种模板都能区分自己的峰。
                if (compact && (a.score - a.alternative < .08f || b.score - b.alternative < .08f)) {
                    cy += yStep
                    continue
                }
                a = search(
                    gray, detail, w, h, cx, cy, small,
                    max(minOffset, a.dx - step), min(maxOffset, a.dx + step), 1, dyLimit, 2, deadline,
                )
                b = search(
                    gray, detail, w, h, cx, cy, large,
                    max(minOffset, b.dx - step), min(maxOffset, b.dx + step), 1, dyLimit, 2, deadline,
                )
                if (a != null && b != null && abs(a.dx - b.dx) <= max(3, (4 * sx).roundToInt()) &&
                    min(a.score, b.score) >= .57f
                ) {
                    val candidate = Candidate(min(a.score, b.score), b.dx, b.dy, cy)
                    candidate.anchor = anchor
                    candidates.add(candidate)
                }
                cy += yStep
            }
        }
        if (candidates.size < 2 || System.nanoTime() >= deadline) return null
        var best = candidates[0]
        for (c in candidates) if (c.score > best.score) best = c
        var support = 0
        var alternative = 0f
        var firstAnchor = Int.MAX_VALUE
        var lastAnchor = Int.MIN_VALUE
        for (c in candidates) {
            if (abs(c.dx - best.dx) <= max(5, (6 * sx).roundToInt())) {
                support++
                if (c.score >= .70f) {
                    firstAnchor = min(firstAnchor, c.anchor)
                    lastAnchor = max(lastAnchor, c.anchor)
                }
            } else {
                alternative = max(alternative, c.score)
            }
        }
        val maxBound = min((800 * sx).roundToInt(), w - (source - left + best.anchor) - large / 2 - radius - 1)
        if (support < 2 || alternative > best.score - (if (compact) .08f else .06f) ||
            best.dx <= minOffset + 1 || best.dx >= maxBound - 1
        ) {
            return null
        }
        // 小窗口辨识度更低：要求分离的水平锚点互相印证，而不是同一位置的重叠行。
        if (localized) {
            // 有些剪影只有一角有纹理：要求三块互不重叠的高置信块横纵都铺开，
            // 而不是放松已有的宽锚点分支。
            if (best.score < .90f || alternative > best.score - .12f ||
                !hasIndependentTriangle(candidates, best, large, deadline)
            ) {
                return null
            }
        } else if (compact && (best.score < .75f || firstAnchor == Int.MAX_VALUE ||
                lastAnchor - firstAnchor < tw / 3)
        ) {
            return null
        }
        val sourceY = max(roiTop, min(roiBottom - th, best.cy + roiTop - th / 2))
        return CaptchaSliderMatcherCore.Result.success(
            best.dx,
            best.dx,
            best.score,
            when {
                localized -> "localized-texture-consensus"
                narrow -> "narrow-texture-consensus"
                compact -> "compact-texture-consensus"
                else -> "interior-texture-consensus"
            },
            (800 * sx).roundToInt(),
            (System.nanoTime() - start) / 1_000_000L,
            source,
            sourceY,
            source + best.dx,
            sourceY + best.dy,
            tw,
            th,
        )
    }

    private fun hasIndependentTriangle(
        candidates: List<Candidate>,
        best: Candidate,
        size: Int,
        deadline: Long,
    ): Boolean {
        val strong = ArrayList<Candidate>()
        for (c in candidates) {
            if (c.score >= .82f && abs(c.dx - best.dx) <= 3 && abs(c.dy - best.dy) <= 2) strong.add(c)
        }
        for (i in strong.indices) {
            for (j in i + 1 until strong.size) {
                if (System.nanoTime() >= deadline || Thread.currentThread().isInterrupted) return false
                val a = strong[i]
                val b = strong[j]
                if (!separate(a, b, size)) continue
                for (k in j + 1 until strong.size) {
                    if (System.nanoTime() >= deadline || Thread.currentThread().isInterrupted) return false
                    val c = strong[k]
                    if (separate(a, c, size) && separate(b, c, size) &&
                        max(a.anchor, max(b.anchor, c.anchor)) - min(a.anchor, min(b.anchor, c.anchor)) >= size &&
                        max(a.cy, max(b.cy, c.cy)) - min(a.cy, min(b.cy, c.cy)) >= size
                    ) {
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun separate(a: Candidate, b: Candidate, size: Int): Boolean =
        abs(a.anchor - b.anchor) >= size || abs(a.cy - b.cy) >= size

    private fun search(
        gray: FloatArray,
        detail: FloatArray,
        w: Int,
        h: Int,
        cx: Int,
        cy: Int,
        size: Int,
        minOffset: Int,
        maxOffset: Int,
        dxStep: Int,
        dyLimit: Int,
        sampleStep: Int,
        deadline: Long,
    ): Candidate? {
        val x0 = cx - size / 2
        val y0 = cy - size / 2
        if (x0 < 0 || y0 - dyLimit < 0 || y0 + size + dyLimit >= h) return null
        var sg = 0.0
        var sd = 0.0
        var gg = 0.0
        var dd = 0.0
        var n = 0
        var maxRow = 0.0
        var y = 0
        while (y < size) {
            var rowEnergy = 0.0
            var x = 0
            while (x < size) {
                val i = (y0 + y) * w + x0 + x
                val g = gray[i].toDouble()
                val d = detail[i].toDouble()
                sg += g
                sd += d
                gg += g * g
                dd += d * d
                n++
                rowEnergy += d * d
                x += sampleStep
            }
            maxRow = max(maxRow, rowEnergy)
            y += sampleStep
        }
        if (n == 0) return null
        val vg = gg - sg * sg / n
        val vd = dd - sd * sd / n
        if (vg / n < 25 || vd / n < 1 || maxRow > dd * .4) return null
        var best: Candidate? = null
        val offsetCount = (maxOffset - minOffset) / dxStep + 1
        if (offsetCount <= 0) return null
        val scoresByOffset = FloatArray(offsetCount) { -1f }
        var dx = minOffset
        while (dx <= maxOffset) {
            var dy = -dyLimit
            while (dy <= dyLimit) {
                if (System.nanoTime() >= deadline || Thread.currentThread().isInterrupted) return null
                var tg = 0.0
                var td = 0.0
                var tgg = 0.0
                var tdd = 0.0
                var pg = 0.0
                var pd = 0.0
                var ty = 0
                while (ty < size) {
                    var tx = 0
                    while (tx < size) {
                        val i = (y0 + ty) * w + x0 + tx
                        val j = i + dy * w + dx
                        val g = gray[j].toDouble()
                        val d = detail[j].toDouble()
                        tg += g
                        td += d
                        tgg += g * g
                        tdd += d * d
                        pg += gray[i] * g
                        pd += detail[i] * d
                        tx += sampleStep
                    }
                    ty += sampleStep
                }
                val dg = sqrt(max(0.0, vg * (tgg - tg * tg / n)))
                val de = sqrt(max(0.0, vd * (tdd - td * td / n)))
                if (dg >= 1e-6 && de >= 1e-6) {
                    val score = min((pg - sg * tg / n) / dg, (pd - sd * td / n) / de).toFloat()
                    val offsetIndex = (dx - minOffset) / dxStep
                    if (offsetIndex in scoresByOffset.indices) {
                        scoresByOffset[offsetIndex] = max(scoresByOffset[offsetIndex], score)
                    }
                    if (best == null || score > best!!.score) best = Candidate(score, dx, dy, cy)
                }
                dy++
            }
            dx += dxStep
        }
        best?.let { candidate ->
            for (i in scoresByOffset.indices) {
                if (abs(minOffset + i * dxStep - candidate.dx) > max(8, dxStep * 3)) {
                    candidate.alternative = max(candidate.alternative, scoresByOffset[i])
                }
            }
        }
        return best
    }
}
