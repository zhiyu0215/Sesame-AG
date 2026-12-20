package io.github.aoguai.sesameag.hook.captcha

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import io.github.aoguai.sesameag.util.Files
import io.github.aoguai.sesameag.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * 拼图历史库（算法之外的另外两条判断依据）：
 * 1. 每次验证成功后把“补齐缺口后的完整图”保存到 `puzzle.zip` 的 `puzzle-complete/` 条目（独立 20 张上限）；
 * 2. 在 `config/puzzle.json` 里按图像记录成功过的缺口位移（同一张图可能有多处）。
 *
 * 判断顺序：同图完整图差异优先 → 历史记录与算法互相校验 → 算法。
 */
internal object CaptchaHistory {
    private const val TAG = "CaptchaHistory"
    private const val JSON_NAME = "puzzle.json"
    private const val MAX_IMAGES = 40

    /** 两张截图算“同一张图”的签名平均差上限（每通道）。 */
    private const val SIGNATURE_TOLERANCE = 12.0

    /** 差异图里判定“有变化”的灰度阈值。 */
    private const val DIFF_THRESHOLD = 26

    /** 照片区相对滑块按钮的上下边界（参考坐标，随高度缩放）。 */
    private const val PHOTO_TOP_FROM_SLIDER = -1120
    private const val PHOTO_BOTTOM_FROM_SLIDER = -190

    private val LOCK = Any()

    class Position(var d: Int, var n: Int)

    class ImageEntry {
        var signature: String? = null
        var blocks: IntArray? = null
        var width = 0
        var height = 0
        val positions = ArrayList<Position>()
        var complete: String? = null
        var filledLeft = -1
        var filledTop = -1
        var filledRight = -1
        var filledBottom = -1
    }

    /** 成功后可落盘的数据：完整图 PNG 在 [prepare] 里补齐，[commit] 里写入。 */
    class Pending(
        val signature: String,
        val width: Int,
        val height: Int,
        val displacement: Int,
        val sourceLeft: Int,
        val sourceTop: Int,
        val sourceRight: Int,
        val sourceBottom: Int,
    ) {
        private val ready = CountDownLatch(1)

        @Volatile
        var completedPng: ByteArray? = null

        fun awaitReady() {
            ready.await(5, TimeUnit.SECONDS)
        }

        fun signalReady() = ready.countDown()
    }

    class Choice(
        val result: CaptchaSliderMatcherCore.Result?,
        val pending: Pending?,
    )

    /** 综合三种依据给出最终位移。任何异常都退回算法结果，不影响原有流程。 */
    fun choose(
        bitmap: Bitmap?,
        sourceLeft: Int,
        sliderScreenY: Float,
        screenTop: Int,
        algorithm: CaptchaSliderMatcherCore.Result?,
    ): Choice {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return Choice(algorithm, null)
        }
        try {
            val width = bitmap.width
            val height = bitmap.height
            val scale = width / 1264f
            val sliderY = (sliderScreenY - screenTop).roundToInt()
            val signature = signature(bitmap, sourceLeft, scale, sliderY) ?: return Choice(algorithm, null)
            val entry: ImageEntry?
            synchronized(LOCK) { entry = nearest(loadLocked(), signature) }
            val expected = max(40, (180 * scale).roundToInt())
            val diff = if (entry == null) null else diffGap(bitmap, entry, sourceLeft, scale, sliderY, expected)
            val recorded = if (entry == null) -1 else bestPosition(entry, width)
            val nearTolerance = max(10, (20 * scale).roundToInt())

            val displacement: Int
            val source: String
            when {
                diff != null -> {
                    displacement = diff[4]
                    source = "history-diff"
                }
                algorithm != null && algorithm.success -> {
                    if (recorded >= 0 && abs(algorithm.displacement - recorded) <= nearTolerance) {
                        displacement = recorded
                        source = "history-record"
                    } else {
                        displacement = algorithm.displacement
                        source = algorithm.method
                    }
                }
                recorded >= 0 -> {
                    displacement = recorded
                    source = "history-record-only"
                }
                else -> return Choice(algorithm, null)
            }

            // 用于成功后补齐完整图的源块区域。
            var templateWidth = expected
            var templateHeight = expected
            var sourceTop = sliderY + (-707 * scale).roundToInt()
            var regionKnown = false
            if (algorithm != null && algorithm.success && algorithm.templateWidth > 0 && algorithm.templateHeight > 0) {
                templateWidth = algorithm.templateWidth
                templateHeight = algorithm.templateHeight
                sourceTop = algorithm.sourceTop
                regionKnown = true
            } else if (diff != null) {
                templateWidth = max(40, diff[2] - diff[0] + 1)
                templateHeight = max(40, diff[3] - diff[1] + 1)
                sourceTop = diff[1]
                regionKnown = true
            } else {
                val piece = CaptchaSliderMatcher.detectPiece(bitmap, sliderScreenY, screenTop, sourceLeft)
                if (piece != null) {
                    templateWidth = max(40, piece[2] - piece[0] + 1)
                    templateHeight = max(40, piece[3] - piece[1] + 1)
                    sourceTop = piece[1]
                    regionKnown = true
                }
            }

            val pending = if (regionKnown) {
                Pending(
                    toHex(signature), width, height, displacement,
                    sourceLeft, max(0, sourceTop), sourceLeft + templateWidth - 1,
                    max(0, sourceTop) + templateHeight - 1,
                )
            } else {
                null
            }

            val result = if (algorithm != null && algorithm.success && displacement == algorithm.displacement &&
                source == algorithm.method
            ) {
                algorithm
            } else {
                CaptchaSliderMatcher.synthetic(
                    displacement, source, if (diff != null) 0.90f else 0.75f, sourceLeft,
                    max(0, sourceTop), templateWidth, templateHeight,
                )
            }
            return Choice(result, pending)
        } catch (t: Throwable) {
            Log.printStackTrace(TAG, t)
            return Choice(algorithm, null)
        }
    }

    /** 工作线程：把源块复制到缺口位置，压成 PNG，供成功时保存。 */
    fun prepare(bitmap: Bitmap?, pending: Pending?) {
        if (pending == null) return
        try {
            if (bitmap == null || bitmap.isRecycled ||
                pending.sourceRight < pending.sourceLeft || pending.sourceBottom < pending.sourceTop
            ) {
                return
            }
            val width = bitmap.width
            val height = bitmap.height
            val completed = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(completed)
                canvas.drawBitmap(bitmap, 0f, 0f, null)
                val src = Rect(pending.sourceLeft, pending.sourceTop, pending.sourceRight + 1, pending.sourceBottom + 1)
                val dst = Rect(
                    pending.sourceLeft + pending.displacement, pending.sourceTop,
                    pending.sourceRight + 1 + pending.displacement, pending.sourceBottom + 1,
                )
                canvas.drawBitmap(bitmap, src, dst, null)
                val buffer = ByteArrayOutputStream()
                if (completed.compress(Bitmap.CompressFormat.PNG, 100, buffer)) {
                    pending.completedPng = buffer.toByteArray()
                }
            } finally {
                completed.recycle()
            }
        } catch (t: Throwable) {
            Log.printStackTrace(TAG, t)
        } finally {
            pending.signalReady()
        }
    }

    /** 工作线程：验证成功后记录位移，并在有完整图时落盘。 */
    fun commit(pending: Pending?) {
        if (pending == null) return
        try {
            pending.awaitReady()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        }
        try {
            synchronized(LOCK) {
                val all = loadLocked()
                val blocks = fromHex(pending.signature)
                var entry = if (blocks != null) nearest(all, blocks) else null
                if (entry == null) {
                    entry = ImageEntry().apply {
                        signature = pending.signature
                        this.blocks = blocks
                        width = pending.width
                        height = pending.height
                    }
                    all.add(entry)
                    while (all.size > MAX_IMAGES) all.removeAt(0)
                }
                mergePosition(entry, pending.displacement)
                pending.completedPng?.let { png ->
                    val name = CaptchaSampleArchive.saveComplete(png)
                    if (name != null) {
                        entry.complete = name
                        entry.filledLeft = pending.sourceLeft + pending.displacement
                        entry.filledTop = pending.sourceTop
                        entry.filledRight = pending.sourceRight + pending.displacement
                        entry.filledBottom = pending.sourceBottom
                    }
                }
                saveLocked(all)
                Log.i(
                    TAG,
                    "已记录成功位移=${pending.displacement}（该图历史位置=${entry.positions.size} 处" +
                        if (pending.completedPng != null) "，已保存完整图）" else "）",
                )
            }
        } catch (t: Throwable) {
            Log.printStackTrace(TAG, t)
        }
    }

    // ------------------------------------------------------------------ 历史记录

    private fun nearest(entries: List<ImageEntry>, blocks: IntArray): ImageEntry? {
        var best: ImageEntry? = null
        var bestDiff = Double.MAX_VALUE
        for (entry in entries) {
            val diff = signatureDiff(entry.blocks, blocks)
            if (diff < bestDiff) {
                bestDiff = diff
                best = entry
            }
        }
        return if (bestDiff <= SIGNATURE_TOLERANCE) best else null
    }

    /** 选出现次数最多的位置，按当前宽度缩放。 */
    private fun bestPosition(entry: ImageEntry, width: Int): Int {
        if (entry.positions.isEmpty()) return -1
        var best = entry.positions[0]
        for (position in entry.positions) if (position.n > best.n) best = position
        return if (entry.width > 0 && entry.width != width) {
            (best.d * width / entry.width.toFloat()).roundToInt()
        } else {
            best.d
        }
    }

    private fun mergePosition(entry: ImageEntry, displacement: Int) {
        val tolerance = max(10, (entry.width * 0.02f).roundToInt())
        for (position in entry.positions) {
            if (abs(position.d - displacement) <= tolerance) {
                position.d = ((position.d * position.n + displacement) / (position.n + 1).toFloat()).roundToInt()
                position.n++
                return
            }
        }
        entry.positions.add(Position(displacement, 1))
    }

    private fun jsonFile(): File = Files.child(Files.CONFIG_DIR, JSON_NAME)

    private fun loadLocked(): MutableList<ImageEntry> {
        val entries = ArrayList<ImageEntry>()
        val file = jsonFile()
        if (!file.isFile) return entries
        try {
            val text = Files.readText(file)
            if (text.isBlank()) return entries
            val images = JSONObject(text).optJSONArray("images") ?: return entries
            for (i in 0 until images.length()) {
                val o = images.optJSONObject(i) ?: continue
                val entry = ImageEntry().apply {
                    signature = o.optString("sig", "")
                    blocks = fromHex(signature)
                    width = o.optInt("width", 0)
                    height = o.optInt("height", 0)
                    complete = o.optString("complete", null)
                    filledLeft = o.optInt("fl", -1)
                    filledTop = o.optInt("ft", -1)
                    filledRight = o.optInt("fr", -1)
                    filledBottom = o.optInt("fb", -1)
                }
                val positions = o.optJSONArray("positions")
                if (positions != null) {
                    for (j in 0 until positions.length()) {
                        val p = positions.optJSONObject(j) ?: continue
                        entry.positions.add(Position(p.optInt("d", 0), p.optInt("n", 1)))
                    }
                }
                entries.add(entry)
            }
        } catch (t: Throwable) {
            Log.printStackTrace(TAG, t)
        }
        return entries
    }

    private fun saveLocked(entries: List<ImageEntry>) {
        try {
            val root = JSONObject().put("version", 1)
            val images = JSONArray()
            for (entry in entries) {
                val o = JSONObject()
                o.put("sig", entry.signature ?: "")
                o.put("width", entry.width)
                o.put("height", entry.height)
                entry.complete?.let { o.put("complete", it) }
                if (entry.filledLeft >= 0) {
                    o.put("fl", entry.filledLeft)
                    o.put("ft", entry.filledTop)
                    o.put("fr", entry.filledRight)
                    o.put("fb", entry.filledBottom)
                }
                val positions = JSONArray()
                for (position in entry.positions) {
                    positions.put(JSONObject().put("d", position.d).put("n", position.n))
                }
                o.put("positions", positions)
                images.put(o)
            }
            root.put("images", images)
            Files.writeAtomically(root.toString(), jsonFile())
        } catch (t: Throwable) {
            Log.printStackTrace(TAG, t)
        }
    }

    // ------------------------------------------------------------------ 完整图差异

    /** 返回 `[gapLeft, gapTop, gapRight, gapBottom, displacement]`；差异不够明显时返回 null。 */
    private fun diffGap(
        current: Bitmap,
        entry: ImageEntry,
        sourceLeft: Int,
        scale: Float,
        sliderY: Int,
        expected: Int,
    ): IntArray? {
        val complete = entry.complete
        if (complete.isNullOrEmpty()) return null
        val png = CaptchaSampleArchive.read(complete) ?: return null
        val reference = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return null
        try {
            val width = current.width
            val height = current.height
            if (reference.width != width || reference.height != height) return null
            val sy = height / 2780f
            val x0 = max(1, sourceLeft + expected + (8 * scale).roundToInt())
            val x1 = width - 2
            val y0 = max(1, sliderY + (PHOTO_TOP_FROM_SLIDER * sy).roundToInt())
            val y1 = min(height - 2, sliderY + (PHOTO_BOTTOM_FROM_SLIDER * sy).roundToInt())
            val rw = x1 - x0 + 1
            val rh = y1 - y0 + 1
            if (rw <= expected || rh <= expected) return null
            val a = IntArray(rw * rh)
            val b = IntArray(rw * rh)
            current.getPixels(a, 0, rw, x0, y0, rw, rh)
            reference.getPixels(b, 0, rw, x0, y0, rw, rh)
            val step = max(2, (2 * scale).roundToInt())
            val gw = rw / step
            val gh = rh / step
            if (gw < 8 || gh < 8) return null
            val mask = BooleanArray(gw * gh)
            val margin = (6 * scale).roundToInt()
            for (gy in 0 until gh) {
                val pixelY = gy * step
                for (gx in 0 until gw) {
                    val i = pixelY * rw + gx * step
                    val ca = a[i]
                    val cb = b[i]
                    val ga = (77 * ((ca shr 16) and 255) + 150 * ((ca shr 8) and 255) + 29 * (ca and 255)) shr 8
                    val gb = (77 * ((cb shr 16) and 255) + 150 * ((cb shr 8) and 255) + 29 * (cb and 255)) shr 8
                    if (abs(ga - gb) <= DIFF_THRESHOLD) continue
                    val px = x0 + gx * step
                    val py = y0 + pixelY
                    // 上一张完整图补过的位置会有填充痕迹，跳过它，避免误判。
                    if (entry.filledLeft >= 0 && px >= entry.filledLeft - margin &&
                        px <= entry.filledRight + margin && py >= entry.filledTop - margin &&
                        py <= entry.filledBottom + margin
                    ) {
                        continue
                    }
                    mask[gy * gw + gx] = true
                }
            }
            return largestGap(mask, gw, gh, x0, y0, step, expected, scale, sourceLeft)
        } catch (t: Throwable) {
            Log.printStackTrace(TAG, t)
            return null
        } finally {
            reference.recycle()
        }
    }

    private fun largestGap(
        mask: BooleanArray,
        gw: Int,
        gh: Int,
        x0: Int,
        y0: Int,
        step: Int,
        expected: Int,
        scale: Float,
        sourceLeft: Int,
    ): IntArray? {
        val seen = BooleanArray(mask.size)
        val queue = IntArray(mask.size)
        val minArea = (expected.toDouble() * expected / (step * step) * 0.10).roundToLong()
        var bestCount = 0
        var bestLeft = 0
        var bestTop = 0
        var bestRight = 0
        var bestBottom = 0
        for (gy in 1 until gh - 1) {
            for (gx in 1 until gw - 1) {
                val index = gy * gw + gx
                if (seen[index]) continue
                if (!mask[index]) {
                    seen[index] = true
                    continue
                }
                var head = 0
                var tail = 0
                queue[tail++] = index
                seen[index] = true
                var minX = gx
                var maxX = gx
                var minY = gy
                var maxY = gy
                while (head < tail) {
                    val point = queue[head++]
                    val px = point % gw
                    val py = point / gw
                    minX = min(minX, px)
                    maxX = max(maxX, px)
                    minY = min(minY, py)
                    maxY = max(maxY, py)
                    if (px > 0 && !seen[point - 1] && mask[point - 1]) {
                        seen[point - 1] = true
                        queue[tail++] = point - 1
                    }
                    if (px + 1 < gw && !seen[point + 1] && mask[point + 1]) {
                        seen[point + 1] = true
                        queue[tail++] = point + 1
                    }
                    if (py > 0 && !seen[point - gw] && mask[point - gw]) {
                        seen[point - gw] = true
                        queue[tail++] = point - gw
                    }
                    if (py + 1 < gh && !seen[point + gw] && mask[point + gw]) {
                        seen[point + gw] = true
                        queue[tail++] = point + gw
                    }
                }
                val bw = (maxX - minX + 1) * step
                val bh = (maxY - minY + 1) * step
                if (bw < expected * 0.45f || bw > expected * 1.6f ||
                    bh < expected * 0.40f || bh > expected * 1.7f
                ) {
                    continue
                }
                if (minX <= 0 || maxX >= gw - 1 || minY <= 0 || maxY >= gh - 1) continue
                val boxArea = (maxX - minX + 1).toLong() * (maxY - minY + 1)
                if (tail < minArea || tail < boxArea * 0.18 || tail <= bestCount) continue
                bestCount = tail
                bestLeft = x0 + minX * step
                bestTop = y0 + minY * step
                bestRight = x0 + maxX * step
                bestBottom = y0 + maxY * step
            }
        }
        if (bestCount == 0) return null
        val displacement = bestLeft - sourceLeft
        if (displacement < (250 * scale).roundToInt() || displacement > (800 * scale).roundToInt()) return null
        return intArrayOf(bestLeft, bestTop, bestRight, bestBottom, displacement)
    }

    // ------------------------------------------------------------------ 签名

    /** 照片区 16x12 块中心像素（RGB），用于判断是不是同一张图。 */
    private fun signature(bitmap: Bitmap, sourceLeft: Int, scale: Float, sliderY: Int): IntArray? {
        val width = bitmap.width
        val height = bitmap.height
        val sy = height / 2780f
        val x0 = max(0, sourceLeft + (180 * scale).roundToInt() + (8 * scale).roundToInt())
        val x1 = width - 1
        val y0 = max(0, sliderY + (PHOTO_TOP_FROM_SLIDER * sy).roundToInt())
        val y1 = min(height - 1, sliderY + (PHOTO_BOTTOM_FROM_SLIDER * sy).roundToInt())
        if (x1 - x0 < 32 || y1 - y0 < 32) return null
        val cols = 16
        val rows = 12
        val blocks = IntArray(cols * rows)
        for (r in 0 until rows) {
            val y = y0 + ((r + 0.5f) * (y1 - y0) / rows).roundToInt()
            for (c in 0 until cols) {
                val x = x0 + ((c + 0.5f) * (x1 - x0) / cols).roundToInt()
                blocks[r * cols + c] = bitmap.getPixel(x.coerceIn(0, width - 1), y.coerceIn(0, height - 1)) and 0xFFFFFF
            }
        }
        return blocks
    }

    private fun signatureDiff(a: IntArray?, b: IntArray?): Double {
        if (a == null || b == null || a.isEmpty() || a.size != b.size) return 255.0
        var sum = 0.0
        for (i in a.indices) {
            val x = a[i]
            val y = b[i]
            sum += abs(((x shr 16) and 255) - ((y shr 16) and 255)) +
                abs(((x shr 8) and 255) - ((y shr 8) and 255)) +
                abs((x and 255) - (y and 255))
        }
        return sum / (a.size * 3.0)
    }

    private fun toHex(blocks: IntArray): String {
        val sb = StringBuilder(blocks.size * 6)
        for (value in blocks) {
            val hex = Integer.toHexString(value and 0xFFFFFF)
            for (i in hex.length until 6) sb.append('0')
            sb.append(hex)
        }
        return sb.toString()
    }

    private fun fromHex(hex: String?): IntArray? {
        if (hex == null || hex.length < 6 || hex.length % 6 != 0) return null
        val count = hex.length / 6
        val blocks = IntArray(count)
        return try {
            for (i in 0 until count) {
                blocks[i] = Integer.parseInt(hex.substring(i * 6, i * 6 + 6), 16)
            }
            blocks
        } catch (_: NumberFormatException) {
            null
        }
    }
}
