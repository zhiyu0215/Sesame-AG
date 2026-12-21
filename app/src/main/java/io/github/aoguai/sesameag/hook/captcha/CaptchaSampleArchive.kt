package io.github.aoguai.sesameag.hook.captcha

import android.graphics.Bitmap
import io.github.aoguai.sesameag.util.Files
import io.github.aoguai.sesameag.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 拼图截图与成功完整图归档：统一收进 `config/puzzle.zip` 单文件，
 * 截图最多保留 [MAX_ENTRIES] 张，成功完整图最多保留 [MAX_COMPLETE] 张，超出时丢最旧的。
 *
 * PNG 本身已压缩，条目用 STORED 直接存字节，避免二次 deflate 的 CPU 开销。
 * 存储层只提供整文件读写，因此追加时先读出旧条目、裁剪最旧的同类条目，再整体写回，
 * 条目总量受上面两个上限约束（最多 40 张小图），内存占用可控。
 */
internal object CaptchaSampleArchive {
    private const val TAG = "CaptchaSampleArchive"

    /** 最多保留的截图张数。 */
    private const val MAX_ENTRIES = 20

    /** 成功完整图单独保留张数，目录仅作为 ZIP 条目前缀存在。 */
    private const val MAX_COMPLETE = 20

    private const val COMPLETE_PREFIX = "puzzle-complete/"
    private const val MAX_ENTRY_BYTES = 16L * 1024 * 1024

    private val LOCK = Any()

    /** 截图包路径，用于日志提示。 */
    fun path(): String = zipFile().absolutePath

    /**
     * 保存一张截图。条目名以 matched 开头的会保留，其余（no-slider/no-track/match-failed）
     * 在验证结束时由 [deleteNonMatched] 清理。
     *
     * @return 条目名；保存失败返回 null
     */
    fun save(bitmap: Bitmap?, tag: String): String? {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        val buffer = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer)) return null
        val name = tag + "-" + timestamp() + ".png"
        return saveBytes(name, buffer.toByteArray())
    }

    /** 把验证成功后补齐缺口的完整图保存为 ZIP 内的 `puzzle-complete/` 条目。 */
    fun saveComplete(data: ByteArray?): String? {
        if (data == null || data.isEmpty()) return null
        val name = COMPLETE_PREFIX + "complete-" + timestamp() + ".png"
        return saveBytes(name, data)
    }

    /** 读取 ZIP 内的成功完整图，供下一次同图对比使用。 */
    fun read(name: String?): ByteArray? {
        if (name.isNullOrEmpty()) return null
        synchronized(LOCK) {
            val entries = loadEntries() ?: return null
            return entries.firstOrNull { it.first == name }?.second
        }
    }

    /** 删掉临时截图，保留 matched 截图和 `puzzle-complete/` 成功完整图。 */
    fun deleteNonMatched(): Int = synchronized(LOCK) {
        val entries = loadEntries() ?: return 0
        val kept = entries.filter { isMatched(it.first) || isComplete(it.first) }
        val deleted = entries.size - kept.size
        if (deleted == 0) return 0
        if (kept.isEmpty()) {
            runCatching { zipFile().delete() }
            return deleted
        }
        if (!writeEntries(kept)) return 0
        deleted
    }

    // ------------------------------------------------------------------ 内部

    private fun saveBytes(name: String, data: ByteArray): String? = synchronized(LOCK) {
        val complete = isComplete(name)
        val entries = (loadEntries() ?: emptyList())
            .filterNot { it.first == name }
            .toMutableList()
        entries.add(name to data)
        val sameClass = entries.withIndex().filter { isComplete(it.value.first) == complete }
        val limit = if (complete) MAX_COMPLETE else MAX_ENTRIES
        val drop = sameClass.size - limit
        val dropped = if (drop > 0) sameClass.take(drop).map { it.index }.toSet() else emptySet()
        val pruned = entries.filterIndexed { index, _ -> index !in dropped }
        if (!writeEntries(pruned)) return null
        name
    }

    /** 读出 ZIP 内全部条目；包不存在或损坏时返回 null。 */
    private fun loadEntries(): List<Pair<String, ByteArray>>? {
        val file = zipFile()
        val bytes = try {
            if (!file.isFile) return emptyList()
            Files.readBytes(file)
        } catch (t: Throwable) {
            Log.printStackTrace(TAG, "读取样本包失败", t)
            return null
        }
        if (bytes.isEmpty()) return emptyList()
        val result = ArrayList<Pair<String, ByteArray>>()
        try {
            ZipInputStream(bytes.inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val size = entry.size
                    if (size > MAX_ENTRY_BYTES) continue
                    val data = zip.readBytes()
                    if (data.isEmpty()) continue
                    result.add(entry.name to data)
                }
            }
        } catch (t: Throwable) {
            Log.printStackTrace(TAG, "解析样本包失败，按空包处理", t)
            return emptyList()
        }
        return result
    }

    private fun writeEntries(entries: List<Pair<String, ByteArray>>): Boolean {
        val buffer = ByteArrayOutputStream()
        try {
            ZipOutputStream(buffer).use { zip ->
                for ((name, data) in entries) {
                    val crc = CRC32().apply { update(data) }
                    val entry = ZipEntry(name).apply {
                        method = ZipEntry.STORED
                        size = data.size.toLong()
                        compressedSize = data.size.toLong()
                        this.crc = crc.value
                    }
                    zip.putNextEntry(entry)
                    zip.write(data)
                    zip.closeEntry()
                }
            }
        } catch (t: Throwable) {
            Log.printStackTrace(TAG, "写入样本包失败", t)
            return false
        }
        val ok = Files.writeBytes(zipFile(), buffer.toByteArray())
        if (!ok) Log.e(TAG, "样本包保存失败: ${path()}")
        return ok
    }

    private fun isComplete(name: String): Boolean = name.startsWith(COMPLETE_PREFIX)

    private fun isMatched(name: String): Boolean = name.startsWith("matched")

    private fun zipFile(): File = Files.child(Files.CONFIG_DIR, "puzzle.zip")

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
}
