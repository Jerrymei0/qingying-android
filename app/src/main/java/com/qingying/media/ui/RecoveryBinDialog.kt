package com.qingying.media.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.qingying.media.data.RecoveryEntry
import com.qingying.media.model.MediaKind
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Recovery actions operate on verified application backups, never on source deletion. */
@Composable
internal fun RecoveryBinDialog(
    entries: List<RecoveryEntry>,
    busy: Boolean,
    message: String?,
    onDismiss: () -> Unit,
    onRestore: (Set<String>) -> Unit,
    onClear: (Set<String>) -> Unit,
) {
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    Dialog(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        BackHandler { if (!busy) onDismiss() }
        Surface(Modifier.fillMaxSize().testTag("recovery_bin"), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 58.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("轻影回收站", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.testTag("recovery_bin_close")) { Text("完成") }
                }
                Text(
                    "共 ${entries.size} 份保护备份 · ${recoverySize(entries.sumOf { it.sizeBytes })}",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 10.dp))
                }
                message?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 10.dp))
                }
                if (entries.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(
                            if (busy) "正在读取回收站…" else "回收站为空\n启用“成功后回收原素材”后，保护备份会保存在这里。",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth().testTag("recovery_bin_list"),
                        contentPadding = PaddingValues(vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(entries, key = { it.id }) { entry ->
                            RecoveryRow(entry, busy, onRestore)
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = { onRestore(entries.map { it.id }.toSet()) },
                        enabled = entries.isNotEmpty() && !busy,
                        modifier = Modifier.weight(1f).testTag("recovery_bin_restore_all"),
                    ) { Text("还原全部") }
                    OutlinedButton(
                        onClick = { confirmClear = true },
                        enabled = entries.isNotEmpty() && !busy,
                        modifier = Modifier.testTag("recovery_bin_clear"),
                    ) { Text("清空") }
                }
                Text(
                    "备份保存在本应用，卸载或清除应用数据会一起删除。还原后请到系统相册查看。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
                )
            }
        }
        if (confirmClear) {
            AlertDialog(
                onDismissRequest = { if (!busy) confirmClear = false },
                modifier = Modifier.testTag("recovery_bin_clear_confirmation"),
                title = { Text("清空轻影回收站？") },
                text = { Text("将永久删除 ${entries.size} 份保护备份。原素材已移除时，将无法通过轻影恢复。") },
                confirmButton = {
                    TextButton(
                        onClick = { confirmClear = false; onClear(entries.map { it.id }.toSet()) },
                        enabled = !busy && entries.isNotEmpty(),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.testTag("recovery_bin_clear_confirm"),
                    ) { Text("永久删除备份") }
                },
                dismissButton = { TextButton(onClick = { confirmClear = false }, enabled = !busy) { Text("取消") } },
            )
        }
    }
}

@Composable
private fun RecoveryRow(entry: RecoveryEntry, busy: Boolean, onRestore: (Set<String>) -> Unit) {
    val date = remember(entry.savedAtMs) {
        DateTimeFormatter.ofPattern("yyMMdd HH:mm:ss", Locale.getDefault())
            .format(Instant.ofEpochMilli(entry.savedAtMs).atZone(ZoneId.systemDefault()))
    }
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(10.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, top = 9.dp, bottom = 9.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(entry.name, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    "${if (entry.kind == MediaKind.VIDEO) "视频" else "照片"} · ${recoverySize(entry.sizeBytes)}",
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text("保存 $date", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { onRestore(setOf(entry.id)) }, enabled = !busy, modifier = Modifier.testTag("recovery_bin_restore:${entry.id}")) {
                Text("还原", fontSize = 12.sp)
            }
        }
    }
}

private fun recoverySize(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(Locale.getDefault(), "%.2f GB", bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024L * 1024 -> String.format(Locale.getDefault(), "%.1f MB", bytes / (1024.0 * 1024))
    bytes >= 1024 -> String.format(Locale.getDefault(), "%.1f KB", bytes / 1024.0)
    else -> "${bytes.coerceAtLeast(0)} B"
}
