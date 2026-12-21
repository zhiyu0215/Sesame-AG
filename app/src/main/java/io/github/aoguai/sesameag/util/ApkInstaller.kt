package io.github.aoguai.sesameag.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import io.github.aoguai.sesameag.data.General
import java.io.File

/**
 * 调起系统安装器安装下载好的 APK。
 *
 * 两个曾经踩过的点：
 * 1. targetSdk 30+ 不能再传 `file://`，必须走 FileProvider 拿到 `content://` 并授予读权限；
 * 2. Android 8.0+ 需要「安装未知应用」权限，没开时直接 startActivity 会失败且没有提示，
 *    所以先检查再用设置页引导用户开启。
 */
object ApkInstaller {
    private const val TAG = "ApkInstaller"

    /** 与 AndroidManifest 里 provider 的 authorities 保持一致。 */
    private const val AUTHORITY = General.MODULE_PACKAGE_NAME + ".fileprovider"

    private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    /** 是否允许安装未知来源应用（8.0 以下恒为 true）。 */
    fun canInstallPackages(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return true
        }
        return context.packageManager.canRequestPackageInstalls()
    }

    /** 打开「安装未知应用」授权页。 */
    fun requestInstallPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return false
        }
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${General.MODULE_PACKAGE_NAME}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "打开安装权限页失败", it) }
            .isSuccess
    }

    /**
     * 启动系统安装程序。
     *
     * @return `null` 表示已成功拉起安装器；否则返回失败原因，供页面直接展示。
     */
    fun install(context: Context, apk: File): String? {
        if (!apk.exists() || apk.length() <= 0L) {
            return "安装包不存在或已损坏，请重新下载"
        }
        if (!canInstallPackages(context)) {
            requestInstallPermission(context)
            return "请先允许「安装未知应用」，返回后再点一次安装"
        }

        val uri: Uri = runCatching {
            FileProvider.getUriForFile(context, AUTHORITY, apk)
        }.getOrElse {
            Log.e(TAG, "无法生成安装包 Uri", it)
            return "无法打开安装包：FileProvider 配置异常"
        }

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIME_TYPE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent) }
            .fold(
                onSuccess = { null },
                onFailure = {
                    Log.e(TAG, "调起安装器失败", it)
                    "没有找到可用的安装程序"
                },
            )
    }
}
