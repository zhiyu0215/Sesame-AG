package io.github.aoguai.sesameag.data

import android.content.Context
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.github.aoguai.sesameag.BuildConfig
import io.github.aoguai.sesameag.util.VersionComparator
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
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
    /** 构建时刻，形如 `202512211133`，仅用于展示旧版 Release 的发包时间。 */
    val buildStamp: String
        get() = buildDate.replace("-", "") + buildTime.replace(":", "")

    /** 当前安装的版本号，CI 构建形如 `0.2.9.1`。 */
    private val currentVersion: String
        get() = BuildConfig.VERSION_NAME

    /**
     * 是否比当前安装的版本更新。
     *
     * 只看版本号：我们的构建规则保证每次发包都迭代小版本（0.2.9.1、0.2.9.2…），
     * 所以「版本号相同」就等价于「已是最新」，不需要再比构建时刻——
     * 旧版 tag 里的日期反而会让同一版本的比较结果飘忽不定。
     */
    fun isNewerThanCurrent(): Boolean {
        if (version.isBlank()) return false
        return VersionComparator.compare(version, currentVersion) > 0
    }

    /** 供页面直接展示的一段话，避免 UI 层自己判断版本高低。 */
    val versionStateText: String
        get() = if (isNewerThanCurrent()) {
            "发现新版本 ${version}，可下载安装。"
        } else {
            "当前已是最新版本（${currentVersion}）。"
        }

    /** 更新日志：CI 里的 `本次更新重点`，去掉首尾空白。 */
    val displayNotes: String
        get() = notes.trim().ifBlank { "此版本未附带更新日志，可点下方「查看发布页」查看。" }

    /**
     * 发布时间的展示形式：`2025-12-21 11:33`（设备本地时区）。
     *
     * GitHub 给的是 UTC（如 `2025-12-21T17:33:55Z`），直接截字符串会差 8 小时，
     * 所以这里用 `Instant` 转成本地时间；解析不了就退回按字符串截断。
     */
    val displayPublishedAt: String
        get() {
            val raw = publishedAt.trim()
            if (raw.isEmpty()) return "未知时间"
            val local = runCatching {
                Instant.parse(raw)
                    .atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
            }.getOrNull()
            return local ?: raw.take(16).replace('T', ' ')
        }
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

    /**
     * 「忽略此版本」只记版本号：装上新版本后这个值自然不再匹配，不需要额外清理。
     *
     * 存在应用私有的 SharedPreferences 里而不是 BaseModel 的配置里——它只影响本页提示，
     * 不该被配置同步/账号切换带走。
     */
    private const val IGNORE_PREFS = "update_prefs"
    private const val KEY_IGNORED_VERSION = "ignored_version"

    @JvmStatic
    fun ignoredVersion(context: Context): String =
        context.getSharedPreferences(IGNORE_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_IGNORED_VERSION, "")
            .orEmpty()
            .trim()

    @JvmStatic
    fun ignoreVersion(
        context: Context,
        version: String,
    ) {
        val normalized = version.trim()
        if (normalized.isEmpty()) return
        context.getSharedPreferences(IGNORE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_IGNORED_VERSION, normalized)
            .apply()
    }

    @JvmStatic
    fun clearIgnoredVersion(context: Context) {
        context.getSharedPreferences(IGNORE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_IGNORED_VERSION)
            .apply()
    }

    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/$OWNER/$REPO/releases/latest"

    /** 网页通道的基址：与 API 同一仓库，但走 github.com，不消耗 API 额度。 */
    private const val GITHUB_BASE = "https://github.com/$OWNER/$REPO"

    /** tag 规范格式：v1.9.0-2025-12-21-1133。 */
    private val tagPattern = Regex("""^v?(.+?)-(\d{4}-\d{2}-\d{2})-(\d{2})(\d{2})$""")

    /** 从跳转地址或页面里抓 `/releases/tag/<tag>`。 */
    private val TAG_IN_LOCATION = Regex("""/releases/tag/([^/?#"\s]+)""")

    /** 资产列表里的 APK 链接。 */
    private val APK_HREF_PATTERN = Regex("""href="([^"]+\.apk)"""")

    /** 资产列表里的发布时间（GitHub 用 relative-time 渲染）。 */
    private val DATETIME_PATTERN = Regex("""datetime="([^"]+)"""")

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            // 下载走同一个客户端：读取超时给足，避免大包在中途被判定超时。
            .readTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val mapper = ObjectMapper()

    /** 取 `releases/latest` 的 302 跳转地址用，必须关掉自动跟随。 */
    private val redirectlessClient: OkHttpClient by lazy {
        client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    /**
     * 查询最新 Release。**阻塞调用**，必须在 IO 线程执行。
     *
     * 先走 GitHub API；未登录时该接口按 IP 限频（60 次／小时），共享出口 IP 容易一直 403。
     * 因此 API 失败后再走一条**不消耗 API 额度**的网页通道：
     * `/releases/latest` 的 302 跳转拿 tag，`/releases/expanded_assets/<tag>` 拿资产列表。
     * 两条都失败才抛异常，并同时带上两边的原因。
     *
     * @throws IOException 网络失败、HTTP 非 2xx、或该 Release 没有附带 APK。
     */
    fun fetchLatestRelease(): AppRelease {
        val apiResult = runCatching { fetchFromApi() }
        apiResult.getOrNull()?.let { return it }

        val htmlResult = runCatching { fetchFromHtml() }
        htmlResult.getOrNull()?.let { return it }

        throw IOException(mergeFailureReason(apiResult, htmlResult))
    }

    /** 通道一：GitHub REST API（能拿到更新日志，正常情况下一条请求搞定）。 */
    private fun fetchFromApi(): AppRelease {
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
                        403 -> "查询更新失败：GitHub 接口限频（未登录每小时 60 次），请稍后重试"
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

    /**
     * 通道二：网页（不占 API 额度）。
     *
     * 拿不到 `body` 里的更新日志，但足以判断版本、拿到 APK 下载地址；
     * 更新日志缺失时页面会提示去发布页查看。
     */
    private fun fetchFromHtml(): AppRelease {
        val tag = resolveLatestTag()
        val assetsHtml = httpGetText("$GITHUB_BASE/releases/expanded_assets/$tag")

        val hrefs = APK_HREF_PATTERN.findAll(assetsHtml)
            .map { it.groupValues[1] }
            .toList()
        val href = hrefs.firstOrNull { it.contains("universal", true) }
            ?: hrefs.firstOrNull()
            ?: throw IOException("最新版本没有附带 APK 文件")

        val downloadUrl = if (href.startsWith("http", true)) href else "https://github.com$href"
        val assetName = downloadUrl.substringAfterLast('/').substringBefore('?')
        val publishedAt = DATETIME_PATTERN.find(assetsHtml)?.groupValues?.get(1).orEmpty()

        val matched = tagPattern.matchEntire(tag)
        return AppRelease(
            tag = tag,
            title = tag,
            notes = "",
            publishedAt = publishedAt,
            pageUrl = "$GITHUB_BASE/releases/tag/$tag",
            version = matched?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: tag.removePrefix("v"),
            buildDate = matched?.groupValues?.get(2).orEmpty(),
            buildTime = matched?.let { "${it.groupValues[3]}:${it.groupValues[4]}" }.orEmpty(),
            assetName = assetName,
            assetSize = 0L,
            downloadUrl = downloadUrl,
        )
    }

    /** `releases/latest` 会 302 跳到 `/releases/tag/<tag>`，从 Location 或页面里取 tag。 */
    private fun resolveLatestTag(): String {
        val request = Request.Builder()
            .url("$GITHUB_BASE/releases/latest")
            .header("Accept", "text/html")
            .header("User-Agent", USER_AGENT)
            .build()

        redirectlessClient.newCall(request).execute().use { response ->
            response.header("Location")?.let { location ->
                TAG_IN_LOCATION.find(location)?.let { return it.groupValues[1] }
            }
            if (!response.isSuccessful) {
                throw IOException("查询更新失败：HTTP ${response.code}")
            }
            val html = response.body?.string().orEmpty()
            return TAG_IN_LOCATION.find(html)?.groupValues[1]
                ?: throw IOException("查询更新失败：无法确认最新版本号")
        }
    }

    private fun httpGetText(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "text/html")
            .header("User-Agent", USER_AGENT)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("查询更新失败：HTTP ${response.code}")
            }
            return response.body?.string().orEmpty()
        }
    }

    /**
     * 两条通道都失败时给出可行动的原因。
     *
     * 优先展示 API 的限频提示：出现它说明网络本身是通的，问题只是额度；
     * 其余情况展示网页通道的失败原因（更接近「连不上」的真实状况）。
     */
    private fun mergeFailureReason(
        apiResult: Result<AppRelease>,
        htmlResult: Result<AppRelease>,
    ): String {
        val apiError = apiResult.exceptionOrNull()
        val htmlError = htmlResult.exceptionOrNull()
        val apiMessage = apiError?.message.orEmpty()
        val htmlMessage = htmlError?.message.orEmpty()

        val primary = when {
            htmlError == null -> apiMessage
            apiMessage.contains("限频") -> apiMessage
            else -> htmlMessage.ifBlank { apiMessage }
        }.ifBlank { "获取最新版本失败，请检查网络后重试" }

        return when {
            apiMessage.isBlank() || htmlMessage.isBlank() -> primary
            apiMessage == htmlMessage -> primary
            else -> "$primary（接口：$apiMessage；网页：$htmlMessage）"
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
