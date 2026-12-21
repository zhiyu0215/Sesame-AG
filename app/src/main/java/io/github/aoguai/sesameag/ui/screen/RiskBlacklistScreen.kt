package io.github.aoguai.sesameag.ui.screen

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
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.aoguai.sesameag.util.RiskBlacklist
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 任务黑名单页。
 *
 * 黑名单是**全局**的：命中风控 3 次的自动条目和用户手动添加的条目都存在同一份文件里，
 * 换账号后依旧生效（反复命中风控是任务本身的问题，不是账号的问题）。
 * 这里只做展示与增删，判定逻辑在 [RiskBlacklist] 与 `TaskFlowEngine`。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RiskBlacklistScreen(onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<RiskBlacklist.Entry>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var showAddDialog by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    suspend fun reload() {
        entries = withContext(Dispatchers.IO) {
            // 界面进程有自己的缓存，进页面和增删后都要重读文件才对得上宿主那边的实际情况。
            runCatching {
                RiskBlacklist.refresh()
                RiskBlacklist.entries()
            }.getOrDefault(emptyList())
        }
        isLoading = false
    }

    LaunchedEffect(Unit) { reload() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("任务黑名单") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = "返回",
                        )
                    }
                },
                actions = {
                    if (entries.isNotEmpty()) {
                        IconButton(onClick = { showClearDialog = true }) {
                            Icon(
                                imageVector = Icons.Outlined.DeleteForever,
                                contentDescription = "清空黑名单",
                            )
                        }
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
            RuleCard()

            message?.let { text ->
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            OutlinedButton(
                onClick = { showAddDialog = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Add,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.size(8.dp))
                Text("手动添加任务")
            }

            when {
                isLoading -> Text(
                    text = "正在读取黑名单…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                entries.isEmpty() -> Text(
                    text = "黑名单为空。同一任务连续命中 3 次风控后会自动出现在这里。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                else -> {
                    Text(
                        text = "共 ${entries.size} 条（自动 ${entries.count { !it.manual }} 条，手动 ${entries.count { it.manual }} 条）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    entries.forEach { entry ->
                        BlacklistRow(
                            entry = entry,
                            onDelete = {
                                scope.launch {
                                    val removed = withContext(Dispatchers.IO) {
                                        runCatching { RiskBlacklist.remove(entry) }.getOrDefault(false)
                                    }
                                    message = if (removed) "已删除：${entry.displayTitle}" else "删除失败，请重试"
                                    reload()
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        AddEntryDialog(
            onDismiss = { showAddDialog = false },
            onConfirm = { module, taskKey ->
                showAddDialog = false
                scope.launch {
                    val added = withContext(Dispatchers.IO) {
                        runCatching { RiskBlacklist.addManually(module, taskKey, taskKey) }.getOrDefault(false)
                    }
                    message = if (added) "已加入黑名单：$taskKey" else "添加失败，请检查模块与任务名是否为空"
                    reload()
                }
            },
        )
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("清空黑名单") },
            text = { Text("将清空全部黑名单与连续命中计数。清空后这些任务会重新尝试，仍可能再次命中风控。") },
            confirmButton = {
                TextButton(onClick = {
                    showClearDialog = false
                    scope.launch {
                        val cleared = withContext(Dispatchers.IO) {
                            runCatching { RiskBlacklist.clearAll() }.getOrDefault(false)
                        }
                        message = if (cleared) "黑名单已清空" else "清空失败，请重试"
                        reload()
                    }
                }) { Text("清空") }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) { Text("取消") }
            },
        )
    }
}

/** 规则说明：为什么要拉黑、连着几次、是否跟账号走。 */
@Composable
private fun RuleCard() {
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
                text = "黑名单规则",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "同一任务连续 ${RiskBlacklist.HITS_TO_BLOCK} 次命中风控（业务限流 / 风控拦截）后自动加入黑名单，" +
                    "之后执行到它会输出「命中黑名单，暂不执行」并直接跳过。",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = "中间只要成功执行过一次就重新计数，偶发风控不会攒成黑名单。黑名单全局生效，更换账号后依然有效。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BlacklistRow(
    entry: RiskBlacklist.Entry,
    onDelete: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${entry.module} · ${entry.displayTitle}",
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        append(if (entry.manual) "手动添加" else entry.reason)
                        if (entry.addedAt > 0) {
                            append(" · ")
                            append(formatTime(entry.addedAt))
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Outlined.Delete,
                    contentDescription = "删除",
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/** 手动添加：模块名按中文模块名归一化，任务名同时作为匹配键。 */
@Composable
private fun AddEntryDialog(
    onDismiss: () -> Unit,
    onConfirm: (module: String, taskKey: String) -> Unit,
) {
    var module by remember { mutableStateOf("") }
    var taskKey by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("手动添加黑名单") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "模块填中文模块名（如 会员、蚂蚁森林），任务填日志里看到的任务名。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = module,
                    onValueChange = { module = it },
                    label = { Text("模块") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = taskKey,
                    onValueChange = { taskKey = it },
                    label = { Text("任务名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(module.trim(), taskKey.trim()) },
                enabled = module.isNotBlank() && taskKey.isNotBlank(),
            ) { Text("添加") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/** 加入时间只到分钟，便于对照日志里的时间点。 */
private fun formatTime(millis: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
