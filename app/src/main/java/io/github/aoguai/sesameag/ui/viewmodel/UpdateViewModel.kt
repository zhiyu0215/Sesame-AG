package io.github.aoguai.sesameag.ui.viewmodel

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.aoguai.sesameag.data.AppRelease
import io.github.aoguai.sesameag.data.AppUpdateRepository
import io.github.aoguai.sesameag.util.Log
import io.github.aoguai.sesameag.util.VersionComparator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 应用更新页的状态机：查询最新 Release → 下载 APK（带进度）→ 交给系统安装。
 *
 * 下载只写在应用私有目录（externalFilesDir/updates，回退 cacheDir/updates），
 * 与 res/xml/update_file_paths.xml 的白名单一一对应，否则 FileProvider 取不到 Uri。
 */
class UpdateViewModel : ViewModel() {

    var isChecking by mutableStateOf(false)
        private set
    var checkedOnce by mutableStateOf(false)
        private set
    var release by mutableStateOf<AppRelease?>(null)
        private set
    var checkError by mutableStateOf<String?>(null)
        private set

    var isDownloading by mutableStateOf(false)
        private set
    var progress by mutableStateOf(0f)
        private set
    var downloadedApk by mutableStateOf<File?>(null)
        private set
    var downloadError by mutableStateOf<String?>(null)
        private set

    /** 用户点过「忽略此版本」时记住的版本号；为空表示没有忽略任何版本。 */
    var ignoredVersion by mutableStateOf("")
        private set

    /** 当前 Release 是否已被用户忽略。 */
    fun isIgnored(release: AppRelease): Boolean =
        release.version.isNotBlank() &&
            ignoredVersion.isNotBlank() &&
            VersionComparator.compare(release.version, ignoredVersion) == 0

    fun loadIgnoredVersion(context: Context) {
        ignoredVersion = AppUpdateRepository.ignoredVersion(context)
    }

    fun ignoreCurrentVersion(context: Context) {
        val version = release?.version ?: return
        AppUpdateRepository.ignoreVersion(context, version)
        ignoredVersion = version.trim()
    }

    fun restoreIgnoredVersion(context: Context) {
        AppUpdateRepository.clearIgnoredVersion(context)
        ignoredVersion = ""
    }

    private var downloadJob: Job? = null

    /** 查询最新 Release。失败只影响本页，不做全局提示。 */
    fun check() {
        if (isChecking) return
        isChecking = true
        checkError = null
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { AppUpdateRepository.fetchLatestRelease() }
            }
            result.onSuccess { latest ->
                release = latest
                downloadedApk = null
                progress = 0f
                downloadError = null
            }.onFailure {
                val reason = it.message ?: it.javaClass.simpleName
                // 错误卡只有几行，完整原因同步进系统日志，便于排查是限频还是网络不通。
                Log.system("Update", "查询最新版本失败：${it.javaClass.simpleName}: $reason")
                checkError = reason
            }
            checkedOnce = true
            isChecking = false
        }
    }

    /** 下载最新 APK，进度回调按 1% 节流，避免每 64KB 触发一次重组。 */
    fun download(context: Context) {
        val latest = release ?: return
        if (isDownloading || downloadedApk != null) return
        isDownloading = true
        downloadError = null
        progress = 0f
        val appContext = context.applicationContext
        downloadJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = AppUpdateRepository.downloadDir(appContext)
                    AppUpdateRepository.cleanupDownloads(dir, latest.assetName)
                    AppUpdateRepository.download(latest, File(dir, latest.assetName)) { read, total ->
                        if (total > 0) {
                            val ratio = (read.toFloat() / total).coerceIn(0f, 1f)
                            val last = progress
                            if (ratio >= 1f || ratio - last >= 0.01f) {
                                progress = ratio
                            }
                        }
                    }
                }
            }
            result.onSuccess {
                progress = 1f
                downloadedApk = it
            }.onFailure {
                progress = 0f
                downloadError = it.message ?: it.javaClass.simpleName
            }
            isDownloading = false
        }
    }

    /** 用户中途离开或手动取消下载。 */
    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        isDownloading = false
        progress = 0f
    }

    override fun onCleared() {
        super.onCleared()
        downloadJob?.cancel()
    }
}
