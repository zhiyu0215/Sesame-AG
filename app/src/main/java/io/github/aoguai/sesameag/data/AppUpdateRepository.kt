package io.github.aoguai.sesameag.data

import android.content.Context
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.github.aoguai.sesameag.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 一条可用的 Release 信息。
 *
 * CI 发布规则（见 `.github/workflows/upstream-build.yml`）：
 * - tag：`v<版本号>-<构建日期>-<构建时刻>`，例如 `v1.9.0-2025-12-21-1133`
 * - 资产：单个 APK，名字形如 `SesameAG-1.9.0-2025-12-21-1133.apk`
 *
 * 因此「哪个更新」按 tag 里的日期+时刻判断，而不是版本号：同一版本号一天可能发多次包。
 */
data class AppRelease(
    val tag: String,
    val title: String,
    val notes: String,
    val publishedAt: String,
    val pageUrl: String,
    val version: String,
    val buildDate: String,
    val buildTime: String,
    val assetName: String,
    val assetSize: Long,
    val downloadUrl: String,
) {
    /** 构建时刻，形如 `202512211133`，用于与当前安装版本比较大小。 */
    val buildStamp: String
        get() = buildDate.replace("-", "") + buildTime.replace(":", "")

    /** 当前安装包的构建时刻，取自 BuildConfig。 */
    private val currentBuildStamp: String
        get() = BuildConfig.BUILD_DATE.replace("-", "") +
            BuildConfig.BUILD_TIME.replace(":", "").take(4)

    /** 版本号不同（tag 解析不出构建时刻时的兜底判断）。 */
    private val versionDiffers: Boolean
        get() = version.isNotBlank() && version != BuildConfig.VERSION_NAME

    /**
     * 是否比当前安装的版本更新。
     *
     * 正常情况下比较构建时刻；如果 tag 不是 CI 规范格式（手工打的 Release），
     * 退化为「版本号不同即认为有新版本」，宁可让用户看到入口也不要漏掉更新。
     */
    fun isNewerThanCurrent(): Boolean {
        if (buildDate.isBlank() || buildTime.isBlank()) {
            return versionDiffers || tag.removePrefix("v") != BuildConfig.VERSION_NAME
        }
        return buildStamp > currentBuildStamp
    }

    /** 更新日志：CI 里的 `本次更新重点`，去掉首尾空白。 */
    val displayNotes: String
        get() = notes.trim().ifBlank { "本次发布没有附带更新日志。" }

    /** 发布时间的展示形式：`2025-12-21 11:33`。 */
    val displayPublishedAt: String
        get() = publishedAt.take(16).replace('T', ' ').ifBlank { "未知时间" }
}

/**
 * 从 GitHub 取本仓库最新 Release，并负责把 APK 下载到本地。
 *
 * 只读公开 API，不需要 token；未登录时每小时 60 次的额度对「手动点更新」完全够用。
 */
object AppUpdateRepository {
    /** 本项目仓库（fork），发布都发生在这里。 */
    private const val OWNER = "zhiyu0215"
    private const val REPO = "Sesame-AG"

    private const val USER_AGENT = "SesameAG-Updater"

    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/$OWNER/$REPO/releases/latest"

    /** tag 规范格式：v1.9.0-2025-12-21-1133。 */
    private val tagPattern = Regex("""^v?(.+?)-(\d{4}-\d{2}-\d{2})-(\d{2})(\d{2})$""")

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            // 下载走同一个客户端：读取超时给足，避免大包在中途被判定超时。
            .readTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val mapper = ObjectMapper()

    /**
     * 查询最新 Release。**阻塞调用**，必须在 IO 线程执行。
     *
     * @throws IOException 网络失败、HTTP 非 2xx、或该 Release 没有附带 APK。
     */
    fun fetchLatestRelease(): AppRelease {
        val request = Request.Builder()
            .url(LATEST_RELEASE_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", USER_AGENT)
            .build()

        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException(
                    when (response.code) {
                        403 -> "查询更新失败：请求过于频繁，请稍后再试"
                        404 -> "查询更新失败：仓库还没有发布过 Release"
                        else -> "查询更新失败：HTTP ${response.code}"
                    },
                )
            }
            val root = runCatching { mapper.readTree(body) }.getOrNull()
                ?: throw IOException("查询更新失败：返回内容无法解析")
            return parseRelease(root)
        }
    }

    private fun parseRelease(root: JsonNode): AppRelease {
        val tag = root.path("tag_name").asText("")
        val notes = root.path("body").asText("")
        val publishedAt = root.path("published_at").asText("")
        val pageUrl = root.path("html_url").asText("")
        val title = root.path("name").asText("").ifBlank { tag }

        // 资产名里可能带 universal 等不同架构后缀，这里只要 APK，优先 universal 单包。
        val apkAssets = root.path("assets").filter { it.path("name").asText("").endsWith(".apk", true) }
        val asset = apkAssets.firstOrNull { it.path("name").asText("").contains("universal", true) }
            ?: apkAssets.firstOrNull()
            ?: throw IOException("最新版本没有附带 APK 文件")

        val assetName = asset.path("name").asText("")
        val downloadUrl = asset.path("browser_download_url").asText("")
        if (downloadUrl.isBlank()) {
            throw IOException("最新版本没有可用的下载地址")
        }

        val matched = tagPattern.matchEntire(tag)
        val version = matched?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: tag.removePrefix("v")
        val buildDate = matched?.groupValues?.get(2).orEmpty()
        val buildTime = matched?.let { "${it.groupValues[3]}:${it.groupValues[4]}" }.orEmpty()

        return AppRelease(
            tag = tag,
            title = title,
            notes = notes,
            publishedAt = publishedAt,
            pageUrl = pageUrl,
            version = version,
            buildDate = buildDate,
            buildTime = buildTime,
            assetName = assetName,
            assetSize = asset.path("size").asLong(0L),
            downloadUrl = downloadUrl,
        )
    }

    /**
     * 安装包下载目录：优先外部私有目录，回退内部 cache。
     * 这两个路径必须与 res/xml/update_file_paths.xml 的白名单一致，否则 FileProvider 取不到 Uri。
     */
    fun downloadDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.cacheDir
        return File(base, "updates").apply { mkdirs() }
    }

    /** 清掉上一次的安装包残留，避免多份 APK 占空间。 */
    fun cleanupDownloads(dir: File, keepName: String) {
        dir.listFiles()?.forEach { file ->
            if (file.name != keepName) {
                runCatching { file.delete() }
            }
        }
    }

    /**
     * 下载 APK 到 [target]。**阻塞调用**，必须在 IO 线程执行。
     *
     * 先写 `.part` 临时文件，成功后再改名，避免中途失败留下一个能被点「安装」的半截 APK。
     *
     * @param onProgress 已下载字节数、总字节数（总长度未知时为 0）。
     */
    fun download(
        release: AppRelease,
        target: File,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
    ): File {
        target.parentFile?.mkdirs()
        val part = File(target.parentFile, "${target.name}.part")

        val request = Request.Builder()
            .url(release.downloadUrl)
            .header("User-Agent", USER_AGENT)
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("下载失败：HTTP ${response.code}")
            }
            val body = response.body ?: throw IOException("下载失败：响应内容为空")
            val total = body.contentLength().takeIf { it > 0 } ?: release.assetSize

            body.byteStream().use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var read = 0L
                    while (true) {
                        val size = input.read(buffer)
                        if (size < 0) break
                        output.write(buffer, 0, size)
                        read += size
                        onProgress(read, total)
                    }
                    output.flush()
                }
            }
        }

        if (target.exists() && !target.delete()) {
            throw IOException("下载失败：无法覆盖旧的安装包")
        }
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        return target
    }
}
