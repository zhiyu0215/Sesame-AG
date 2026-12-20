package io.github.aoguai.sesameag.hook.captcha

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 深色弧形轮廓上半部分被遮挡时的窄兜底匹配：把轮廓点的梯度方向平移到目标位置，
 * 要求方向一致（点积 ≥ 0.90）的覆盖率很高，并且与次优峰有明显间隔。
 *
 * 逐行等价移植自 Sesame-GR 的 `PuzzleOccludedContourMatcher`。
 */
internal object CaptchaOccludedContourMatcher {

    private class Point(val x: Int, val y: Int, val gx: Float, val gy: Float)

    fun estimate(
        width: Int,
        height: Int,
        sliderY: Float,
        screenTop: Int,
        reader: CaptchaSliderMatcherCore.PixelReader?,
        budgetMs: Long,
        sourceOverride: Int,
    ): CaptchaSliderMatcherCore.Result? {
        val started = System.nanoTime()
        val deadline = started + budgetMs * 1_000_000L
        val sx = width / 1264f
        val sy = height / 2780f
        val source = if (sourceOverride >= 0) sourceOverride else (166 * sx).roundToInt()
        val tw = max(72, (180 * sx).roundToInt())
        val th = max(72, (180 * sx).roundToInt())
        val sliderLocalY = (sliderY - screenTop).roundToInt()
        val top = sliderLocalY + (-707 * sy).roundToInt()
        val bottom = sliderLocalY + (-287 * sy).roundToInt()
        val left = max(1, source - 2)
        val roiTop = max(1, top - (34 * sy).roundToInt())
        val w = min(width - 1, source + tw + (800 * sx).roundToInt() + 2) - left
        val h = min(height - 1, bottom + th + (34 * sy).roundToInt()) - roiTop
        if (budgetMs <= 0 || source < 3 || w <= tw || h <= th || w.toLong() * h > 4_000_000L) return null
        if (reader == null) return null
        val colors = IntArray(w * h)
        try {
            reader.read(left, roiTop, w, h, colors)
        } catch (_: Exception) {
            return null
        }
        val gray = FloatArray(colors.size)
        val gx = FloatArray(colors.size)
        val gy = FloatArray(colors.size)
        val mag = FloatArray(colors.size)
        for (i in colors.indices) {
            val c = colors[i]
            gray[i] = (77 * ((c ushr 16) and 255) + 150 * ((c ushr 8) and 255) + 29 * (c and 255)) / 256f
        }
        val r = max(2, (2 * sx).roundToInt())
        for (y in r until h - r) {
            if (System.nanoTime() >= deadline || Thread.currentThread().isInterrupted) return null
            for (x in r until w - r) {
                val i = y * w + x
                val dx = gray[i + r] - gray[i - r]
                val dy = gray[i + r * w] - gray[i - r * w]
                val m = sqrt(dx * dx + dy * dy)
                mag[i] = m
                if (m > 0) {
                    gx[i] = dx / m
                    gy[i] = dy / m
                }
            }
        }
        val seen = BooleanArray(colors.size)
        val queue = IntArray(tw * h)
        val x0 = source - left
        val x1 = x0 + tw
        val y0 = max(r, top - roiTop)
        val y1 = min(h - r, bottom - roiTop + th)
        var best = 0f
        var second = 0f
        var bestDx = 0
        var bestDy = 0
        var bx0 = 0
        var by0 = 0
        var bx1 = 0
        var by1 = 0
        val scores = FloatArray((800 * sx).roundToInt() + 1)
        for (y in y0 until y1) {
            if (System.nanoTime() >= deadline || Thread.currentThread().isInterrupted) return null
            for (x in x0 until x1) {
                val idx = y * w + x
                if (seen[idx] || gray[idx] >= 100) continue
                var head = 0
                var tail = 0
                queue[tail++] = idx
                seen[idx] = true
                var minX = x
                var maxX = x
                var minY = y
                var maxY = y
                var sumX = 0.0
                var sumY = 0.0
                var sumXX = 0.0
                var sumYY = 0.0
                var sumXY = 0.0
                while (head < tail) {
                    val i = queue[head++]
                    val px = i % w
                    val py = i / w
                    minX = min(minX, px)
                    maxX = max(maxX, px)
                    minY = min(minY, py)
                    maxY = max(maxY, py)
                    sumX += px
                    sumY += py
                    sumXX += px.toDouble() * px
                    sumYY += py.toDouble() * py
                    sumXY += px.toDouble() * py
                    for (n in intArrayOf(i - 1, i + 1, i - w, i + w)) {
                        val nx = n % w
                        val ny = n / w
                        if (nx in x0 until x1 && ny in y0 until y1 && !seen[n] && gray[n] < 100) {
                            seen[n] = true
                            queue[tail++] = n
                        }
                    }
                }
                val bw = maxX - minX + 1
                val bh = maxY - minY + 1
                if (tail == 0) continue
                val fill = tail / (bw * bh).toDouble()
                val vx = sumXX / tail - (sumX / tail).pow(2)
                val vy = sumYY / tail - (sumY / tail).pow(2)
                val cov = sumXY / tail - sumX * sumY / (tail * tail.toDouble())
                val curvature = (vx * vy - cov * cov) / max(1.0, (vx + vy) * (vx + vy))
                if (bw < 40 * sx || bw > tw - 4 || bh < 70 * sy || bh > th || fill < .03 || fill > .18 ||
                    curvature < .003 || minX <= x0 + 1 || maxX >= x1 - 2 || minY <= y0 + 1 || maxY >= y1 - 2
                ) {
                    continue
                }
                // 上半部分可能被帮助/刷新按钮盖住：保留下半段弯曲部分，
                // 直边过不了协方差曲率门限。
                val points = ArrayList<Point>()
                val step = max(2, (3 * sx).roundToInt())
                for (k in 0 until tail) {
                    val i = queue[k]
                    val px = i % w
                    val py = i / w
                    if (py < minY + bh / 4 || px % step != 0 || py % step != 0 || mag[i] < 70) continue
                    points.add(Point(px, py, gx[i], gy[i]))
                }
                if (points.size < 18) continue
                val minDx = (250 * sx).roundToInt()
                val maxDx = min(scores.size - 1, w - maxX - r - 2)
                val dyLimit = max(2, (6 * sy).roundToInt())
                var dx = minDx
                while (dx <= maxDx) {
                    if (System.nanoTime() >= deadline || Thread.currentThread().isInterrupted) return null
                    var dy = -dyLimit
                    while (dy <= dyLimit) {
                        var total = 0f
                        var support = 0
                        for (p in points) {
                            var hit = 0f
                            val cx = p.x + dx
                            val cy = p.y + dy
                            for (yy in cy - 2..cy + 2) {
                                for (xx in cx - 2..cx + 2) {
                                    val j = yy * w + xx
                                    if (j < 0 || j >= mag.size || mag[j] < 45) continue
                                    val dot = abs(p.gx * gx[j] + p.gy * gy[j])
                                    if (dot >= .90f) hit = max(hit, dot * min(1f, mag[j] / 70))
                                }
                            }
                            total += hit
                            if (hit >= .8f) support++
                        }
                        val score = total / points.size
                        if (support >= points.size * .80) {
                            scores[dx] = max(scores[dx], score)
                            if (score > best) {
                                best = score
                                bestDx = dx
                                bestDy = dy
                                bx0 = minX
                                by0 = minY
                                bx1 = maxX
                                by1 = maxY
                            }
                        }
                        dy++
                    }
                    dx++
                }
            }
        }
        for (dx in scores.indices) {
            if (abs(dx - bestDx) > (12 * sx).roundToInt()) second = max(second, scores[dx])
        }
        // 要求高定向边缘覆盖率且独立峰间隔足够大。这是新增兜底，
        // 旧分支的分数、容差与判定保持不变。
        if (best < .82f || best - second < .20f || abs(bestDy) > (6 * sy).roundToInt() ||
            bestDx <= (250 * sx).roundToInt() + 2 || bestDx >= (800 * sx).roundToInt() - 2
        ) {
            return null
        }
        return CaptchaSliderMatcherCore.Result.success(
            bestDx,
            bestDx,
            best,
            "occluded-contour-consensus",
            (800 * sx).roundToInt(),
            (System.nanoTime() - started) / 1_000_000,
            left + bx0,
            roiTop + by0,
            left + bx0 + bestDx,
            roiTop + by0 + bestDy,
            bx1 - bx0 + 1,
            by1 - by0 + 1,
        )
    }
}
