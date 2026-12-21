package io.github.aoguai.sesameag.ui.screen

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.aoguai.sesameag.BuildConfig
import io.github.aoguai.sesameag.data.AppRelease
import io.github.aoguai.sesameag.data.General
import io.github.aoguai.sesameag.ui.viewmodel.UpdateViewModel
import io.github.aoguai.sesameag.util.ApkInstaller
import java.util.Locale

/**
 * 应用更新页：展示最新 Release 的版本与更新日志，并在本页完成下载与安装。
 *
 * 状态机（都在 [UpdateViewModel] 里）：
 * 检查中 → 有更新 / 已是最新 → 下载中（进度条）→ 已下载（按钮变「点击安装」）→ 交给系统安装器。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdateScreen(
    onBack: () -> Unit,
    vm: UpdateViewModel = viewModel(),
) {
    val context = LocalContext.current

    // 进页面就自动查一次，用户也可以手动重试。
    LaunchedEffect(Unit) {
        vm.loadIgnoredVersion(context)
        if (!vm.checkedOnce) {
            vm.check()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("应用更新") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = "返回",
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CurrentVersionCard()

            when {
                vm.isChecking -> CheckingCard()

                vm.checkError != null -> TipsCard(
                    title = "获取最新版本失败",
                    // 除了原因，再给一条不依赖本页网络的兜底路径，浏览器能打开就能装。
                    body = vm.checkError.orEmpty() +
                        "\n\n也可以在浏览器打开下面地址手动下载：\n" +
                        "${General.PROJECT_HOMEPAGE_URL}/releases",
                    actionText = "重试",
                    onAction = { vm.check() },
                )

                vm.release != null -> ReleaseSection(
                    release = vm.release!!,
                    vm = vm,
                )

                // 首次进入还没开始查（例如自动检查被跳过）时给个手动入口。
                else -> TipsCard(
                    title = "还没有检查更新",
                    body = "点击下面按钮获取最新 Release 信息。",
                    actionText = "检查更新",
                    onAction = { vm.check() },
                )
            }
        }
    }
}

/** 当前安装版本 + 构建时刻，避免用户分不清手里的包是哪次 CI 出的。 */
@Composable
private fun CurrentVersionCard() {
    InfoCard(title = "当前版本") {
        Text(
            text = "${BuildConfig.VERSION_NAME}（构建号 ${BuildConfig.VERSION_CODE}）",
            style = MaterialTheme.typography.bodyLarge,
        )
        Text(
            text = "构建于 ${BuildConfig.BUILD_DATE} ${BuildConfig.BUILD_TIME}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CheckingCard() {
    InfoCard(title = "检查更新") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            Spacer(modifier = Modifier.size(12.dp))
            Text(text = "正在获取最新版本…", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** 更新信息 + 更新日志 + 下载/安装按钮。 */
@Composable
private fun ReleaseSection(
    release: AppRelease,
    vm: UpdateViewModel,
) {
    val context = LocalContext.current
    val newer = release.isNewerThanCurrent()

    InfoCard(title = "最新版本") {
        Text(
            text = release.title.ifBlank { release.tag },
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = "版本 ${release.version.ifBlank { release.tag }} · 发布于 ${release.displayPublishedAt}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            // 版本高低只由 AppRelease 判断一次，避免页面和逻辑各写一套比较规则。
            text = release.versionStateText,
            style = MaterialTheme.typography.bodyMedium,
            color = if (newer) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }

    InfoCard(title = "更新日志") {
        Text(
            text = release.displayNotes,
            style = MaterialTheme.typography.bodyMedium,
        )
    }

    // 版本号一致时只展示更新日志，不提供下载入口：避免用户把同一个包又装一遍。
    // 被忽略的版本同样收起下载入口，但给一键恢复，避免用户点了忽略后再也找不到入口。
    val ignored = vm.isIgnored(release)
    when {
        !newer -> {
            Text(
                text = "无需下载，当前版本已是仓库里最新的构建。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        ignored -> {
            Text(
                text = "已忽略版本 ${release.version}，有新版本时会重新提醒。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = { vm.restoreIgnoredVersion(context) }) {
                Text("取消忽略")
            }
        }

        else -> {
            DownloadOrInstallAction(release = release, vm = vm)

            val apk = vm.downloadedApk
            if (apk != null) {
                Text(
                    text = "安装包已下载：${apk.name}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // 下载中不给「忽略」，否则按钮一按就把正在下载的任务藏起来，用户会以为卡住了。
            if (!vm.isDownloading) {
                TextButton(onClick = { vm.ignoreCurrentVersion(context) }) {
                    Text("忽略此版本")
                }
            }
        }
    }

    OutlinedButton(
        onClick = {
            // 打不开系统安装器时给出可操作的原因，而不是静默失败。
            val intent = android.content.Intent(
                android.content.Intent.ACTION_VIEW,
                android.net.Uri.parse(release.pageUrl),
            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
                .onFailure { Toast.makeText(context, "无法打开浏览器", Toast.LENGTH_SHORT).show() }
        },
    ) {
        Icon(
            imageVector = Icons.Outlined.OpenInNew,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.size(8.dp))
        Text("在浏览器中查看发布页")
    }
}

/** 主操作区：下载中显示进度条，下载完变成「点击安装」。 */
@Composable
private fun DownloadOrInstallAction(
    release: AppRelease,
    vm: UpdateViewModel,
) {
    val context = LocalContext.current
    val downloaded = vm.downloadedApk

    when {
        vm.isDownloading -> {
            val percent = (vm.progress * 100f).toInt().coerceIn(0, 100)
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(text = "正在下载安装包", style = MaterialTheme.typography.bodyMedium)
                    Text(text = "$percent%", style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { vm.progress },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = { vm.cancelDownload() }) {
                        Text("取消下载")
                    }
                }
            }
        }

        downloaded != null -> {
            Button(
                onClick = {
                    if (!ApkInstaller.canInstallPackages(context)) {
                        // Android 8+ 需要用户先允许「安装未知应用」，直接把设置页递给用户。
                        Toast.makeText(context, "请先允许本应用安装未知应用", Toast.LENGTH_LONG).show()
                        ApkInstaller.requestInstallPermission(context)
                    } else {
                        // install() 返回错误文案（null 表示已成功拉起安装器）
                        val error = ApkInstaller.install(context, downloaded)
                        if (error != null) {
                            Toast.makeText(context, error, Toast.LENGTH_LONG).show()
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("点击安装")
            }
        }

        else -> {
            Button(
                onClick = { vm.download(context) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Download,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.size(8.dp))
                Text("下载更新（${formatSize(release.assetSize)}）")
            }
            val downloadError = vm.downloadError
            if (downloadError != null) {
                Text(
                    text = "下载失败：$downloadError",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun InfoCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            content()
        }
    }
}

@Composable
private fun TipsCard(
    title: String,
    body: String,
    actionText: String,
    onAction: () -> Unit,
) {
    InfoCard(title = title) {
        Text(text = body, style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = onAction) {
            Text(actionText)
        }
    }
}

/** 安装包体积；小于 1MB 时退回 KB，避免显示成 0.0 MB。 */
private fun formatSize(bytes: Long): String {
    if (bytes <= 0L) return "未知大小"
    val mb = bytes / 1024.0 / 1024.0
    return if (mb >= 1.0) {
        String.format(Locale.US, "%.1f MB", mb)
    } else {
        String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    }
}
