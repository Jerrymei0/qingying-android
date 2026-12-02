@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.qingying.media.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.qingying.media.MediaViewModel
import com.qingying.media.model.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** A selection draft lives above this dialog; only the bottom action commits it. */
@Composable
internal fun MediaPickerDialog(
    state: MediaUiState,
    gridState: LazyGridState,
    selectedUris: List<String>,
    onToggle: (String) -> Unit,
    onClear: () -> Unit,
    onCancel: () -> Unit,
    onConfirm: () -> String?,
    model: MediaViewModel,
    requestPermission: () -> Unit,
    importFiles: () -> Unit,
    refresh: () -> Unit,
) {
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var selectionError by rememberSaveable { mutableStateOf<String?>(null) }
    val selectionOrder = remember(selectedUris) {
        selectedUris.withIndex().associate { (index, uri) -> uri to index + 1 }
    }
    val scope = remember(state.sortMode, state.descending, state.filter, state.selectedAlbums) {
        pickerScope(state.sortMode, state.descending, state.filter, state.selectedAlbums)
    }
    var restoredScope by remember { mutableStateOf<String?>(null) }
    val latestState by rememberUpdatedState(state)
    val latestScope by rememberUpdatedState(scope)
    val latestRestoredScope by rememberUpdatedState(restoredScope)
    val savePosition = {
        val current = latestState
        if (latestRestoredScope == latestScope && !current.loading) {
            pickerVisibleBookmark(gridState, current.assets, current.sortMode, latestScope)?.let(model::setPickerBookmark)
        }
    }
    // Restore once for this opening/scope. Ordinary refreshes retain Compose's URI keys.
    LaunchedEffect(scope, state.loading, state.assets) {
        if (restoredScope != scope && !state.loading && state.assets.isNotEmpty()) {
            val bookmark = state.pickerBookmark?.takeIf { it.scope == scope }
            gridState.scrollToItem(
                index = bookmark?.let { pickerRestoreIndex(state.assets, it, state.sortMode) } ?: 0,
                scrollOffset = bookmark?.offsetPx?.coerceAtLeast(0) ?: 0,
            )
            restoredScope = scope
        }
    }
    LaunchedEffect(scope, restoredScope, state.loading, state.assets) {
        if (restoredScope == scope && !state.loading && state.assets.isNotEmpty()) {
            snapshotFlow {
                Triple(gridState.firstVisibleItemIndex, gridState.firstVisibleItemScrollOffset, gridState.isScrollInProgress)
            }.collectLatest {
                // Avoid preference writes for every pixel, but retain the final resting place.
                delay(350)
                savePosition()
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose { savePosition() }
    }
    val dismissPicker = { savePosition(); onCancel() }
    Dialog(
        onDismissRequest = dismissPicker,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        BackHandler(enabled = !settingsOpen, onBack = dismissPicker)
        Surface(Modifier.fillMaxSize().testTag("media_picker"), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = dismissPicker, modifier = Modifier.testTag("media_picker_cancel")) { Text("取消") }
                    Text("选择照片和视频", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), fontSize = 16.sp)
                    if (state.loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    TextButton(
                        onClick = { settingsOpen = true },
                        modifier = Modifier.testTag("media_picker_settings").semantics { contentDescription = "图库设置与导入" },
                        contentPadding = PaddingValues(horizontal = 12.dp),
                    ) { Text("⋯", fontSize = 26.sp) }
                }

                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                    if (state.assets.isEmpty()) {
                        PickerEmptyState(state, requestPermission, importFiles, model, Modifier.fillMaxSize())
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(MediaSelection.columns(maxWidth.value)),
                            state = gridState,
                            modifier = Modifier.fillMaxSize().testTag("media_picker_grid"),
                            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            items(state.assets, key = { it.uri }, contentType = { "media_thumbnail" }) { asset ->
                                PickerTile(asset, state.sortMode, selectionOrder[asset.uri]) {
                                    selectionError = null
                                    onToggle(asset.uri)
                                }
                            }
                        }
                    }
                }

                Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 3.dp) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
                        Row(Modifier.fillMaxWidth().heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("已选 ${selectedUris.size} 项", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                            if (selectedUris.isNotEmpty()) {
                                TextButton(onClick = { selectionError = null; onClear() }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                                    Text("清空", fontSize = 12.sp)
                                }
                            }
                        }
                        selectionError?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(bottom = 6.dp)) }
                        Button(
                            onClick = { savePosition(); selectionError = onConfirm() },
                            enabled = selectedUris.isNotEmpty() && !state.loading && !state.export.running,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("media_picker_confirm"),
                        ) { Text("加入 ${selectedUris.size} 项并返回") }
                    }
                }
            }
        }
        if (settingsOpen) {
            PickerSettings(
                state, model,
                onDismiss = { settingsOpen = false },
                requestPermission = { settingsOpen = false; requestPermission() },
                importFiles = { settingsOpen = false; importFiles() },
                refresh = { settingsOpen = false; refresh() },
            )
        }
    }
}

@Composable
private fun PickerTile(asset: MediaAsset, sortMode: SortMode, order: Int?, toggle: () -> Unit) {
    val isSelected = order != null
    val timestamp = remember(asset, sortMode) { pickerTimestamp(asset, sortMode) }
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("media_picker_item:${asset.uri}")
            .clickable(role = Role.Checkbox, onClick = toggle)
            .semantics {
                selected = isSelected
                contentDescription = buildString {
                    append(asset.name)
                    if (asset.kind == MediaKind.VIDEO) append("，视频 ${pickerDuration(asset.durationMs)}")
                    append("，${timestamp.description}")
                    if (isSelected) append("，已选第 $order 项")
                }
            },
        shape = RoundedCornerShape(3.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = if (isSelected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
    ) {
        Column {
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
            MediaThumbnail(asset, Modifier.fillMaxSize().clip(RoundedCornerShape(3.dp)))
            if (isSelected) Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)))
            if (asset.kind == MediaKind.VIDEO) {
                Text(
                    pickerDuration(asset.durationMs), color = Color.White, fontSize = 10.sp,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(3.dp)
                        .background(Color(0xB3000000), RoundedCornerShape(3.dp)).padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
            Surface(
                modifier = Modifier.align(Alignment.TopEnd).padding(5.dp).size(23.dp),
                shape = CircleShape,
                color = if (isSelected) MaterialTheme.colorScheme.primary else Color(0x60000000),
                border = if (isSelected) null else BorderStroke(1.dp, Color.White.copy(alpha = 0.9f)),
            ) {
                if (order != null) Box(contentAlignment = Alignment.Center) {
                    Text(order.toString(), color = MaterialTheme.colorScheme.onPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        Text(
            timestamp.text,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 9.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 3.dp, vertical = 4.dp)
                .testTag("media_picker_time:${asset.uri}"),
        )
        }
    }
}

internal data class PickerTimestamp(val text: String, val description: String)

/** Match MediaOrdering's fallback while labelling the timestamp's actual source. */
internal fun pickerTimestamp(asset: MediaAsset, mode: SortMode): PickerTimestamp {
    val candidates = when (mode) {
        SortMode.TAKEN -> listOf("拍摄" to asset.dateTakenMs, "添加" to asset.dateAddedMs, "修改" to asset.dateModifiedMs)
        SortMode.MODIFIED -> listOf("修改" to asset.dateModifiedMs, "添加" to asset.dateAddedMs)
        SortMode.ADDED -> listOf("添加" to asset.dateAddedMs, "修改" to asset.dateModifiedMs)
    }
    val chosen = candidates.firstOrNull { it.second > 0 }
        ?: return PickerTimestamp("暂无时间", "没有可用的${sortLabel(mode)}")
    val date = Instant.ofEpochMilli(chosen.second).atZone(ZoneId.systemDefault())
    val short = DateTimeFormatter.ofPattern("yyMMdd HH:mm:ss", Locale.getDefault()).format(date)
    val full = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(date)
    val requested = when (mode) { SortMode.TAKEN -> "拍摄"; SortMode.MODIFIED -> "修改"; SortMode.ADDED -> "添加" }
    val fallback = if (chosen.first == requested) "" else "${requested}时间缺失，使用"
    return PickerTimestamp(short, "$fallback${chosen.first}时间 $full")
}

@Composable
private fun PickerEmptyState(
    state: MediaUiState,
    requestPermission: () -> Unit,
    importFiles: () -> Unit,
    model: MediaViewModel,
    modifier: Modifier,
) {
    Column(modifier.padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(
            when {
                state.loading -> "正在读取素材…"
                state.allAssets.isNotEmpty() -> "这个筛选条件下没有素材"
                else -> "还没有可见的照片和视频"
            },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!state.loading) {
            Spacer(Modifier.height(12.dp))
            if (state.allAssets.isNotEmpty()) {
                TextButton(onClick = { model.setFilter(AssetFilter.ALL); model.setAlbum(null) }) { Text("显示全部素材") }
            } else {
                if (!state.permissionGranted || state.partialAccess) {
                    Button(onClick = requestPermission) { Text(if (state.partialAccess) "调整图库访问范围" else "授权照片和视频") }
                }
                TextButton(onClick = importFiles) { Text("导入文件") }
            }
        }
    }
}

@Composable
private fun PickerSettings(
    state: MediaUiState,
    model: MediaViewModel,
    onDismiss: () -> Unit,
    requestPermission: () -> Unit,
    importFiles: () -> Unit,
    refresh: () -> Unit,
) {
    var foldersOpen by rememberSaveable { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.testTag("media_picker_settings_sheet")) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("图库设置", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text("完成") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = importFiles, modifier = Modifier.weight(1f)) { Text("导入文件") }
                OutlinedButton(onClick = refresh, modifier = Modifier.weight(1f)) { Text("刷新图库") }
            }
            if (!state.permissionGranted || state.partialAccess) {
                Text(if (state.partialAccess) "当前只有部分照片和视频可见" else "授权后可直接浏览手机图库", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                OutlinedButton(onClick = requestPermission) { Text(if (state.partialAccess) "调整访问范围" else "授权图库") }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Choice(sortLabel(state.sortMode), SortMode.entries.map { it to sortLabel(it) }, model::setSort, Modifier.weight(1f))
                TextButton(onClick = model::toggleSortDirection) { Text(if (state.descending) "新 → 旧" else "旧 → 新", fontSize = 12.sp) }
            }
            Text(
                when (state.sortMode) {
                    SortMode.TAKEN -> "按拍摄时间排列；缺失时使用添加时间"
                    SortMode.MODIFIED -> "按文件修改时间，照片与视频混合排列"
                    SortMode.ADDED -> "按添加到手机的时间；手动文件按导入时间"
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(AssetFilter.ALL to "全部", AssetFilter.IMAGES to "照片", AssetFilter.VIDEOS to "视频").forEach { (filter, label) ->
                    FilterChip(selected = state.filter == filter, onClick = { model.setFilter(filter) }, label = { Text(label) })
                }
            }
            if (state.albums.isNotEmpty()) {
                OutlinedButton(
                    onClick = { foldersOpen = true },
                    modifier = Modifier.fillMaxWidth().testTag("media_picker_folders"),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Text(
                        when (state.selectedAlbums.size) {
                            0 -> "全部文件夹"
                            1 -> state.selectedAlbums.first()
                            else -> "已选 ${state.selectedAlbums.size} 个文件夹"
                        },
                        modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text("▾")
                }
            }
            Text("${state.assets.size} 项可见 · 图库共 ${state.allAssets.size} 项", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (foldersOpen) {
        PickerFolderDialog(
            albums = state.albums,
            selectedAlbums = state.selectedAlbums,
            onDismiss = { foldersOpen = false },
            onApply = { model.setAlbums(it); foldersOpen = false },
        )
    }
}

@Composable
private fun PickerFolderDialog(
    albums: List<String>,
    selectedAlbums: Set<String>,
    onDismiss: () -> Unit,
    onApply: (Set<String>) -> Unit,
) {
    var draft by remember { mutableStateOf(selectedAlbums.toSet()) }
    val folders = remember(albums, selectedAlbums) { (albums + selectedAlbums).distinct().sorted() }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("media_picker_folder_dialog"),
        title = { Text("选择文件夹") },
        text = {
            Column {
                Text("可同时勾选多个文件夹，照片与视频会合并排列。", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                FolderRow("全部文件夹", draft.isEmpty(), { draft = emptySet() }, Modifier.testTag("media_picker_folder_all"))
                HorizontalDivider()
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 340.dp)) {
                    items(folders, key = { it }) { folder ->
                        FolderRow(folder, folder in draft, {
                            draft = if (folder in draft) draft - folder else draft + folder
                        }, Modifier.testTag("media_picker_folder:$folder"))
                    }
                }
                Text(
                    if (draft.isEmpty()) "显示全部文件夹" else "已选 ${draft.size} 个文件夹",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onApply(draft) }, modifier = Modifier.testTag("media_picker_folders_apply")) { Text("应用") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun FolderRow(label: String, checked: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().toggleable(value = checked, role = Role.Checkbox, onValueChange = { onToggle() })
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Text(label, modifier = Modifier.weight(1f).padding(start = 8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

private fun pickerVisibleBookmark(
    gridState: LazyGridState,
    assets: List<MediaAsset>,
    mode: SortMode,
    scope: String,
): PickerBookmark? {
    val visible = gridState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == gridState.firstVisibleItemIndex }
        ?: return null
    val index = assets.indexOfFirst { it.uri == visible.key }
    if (index < 0) return null
    val asset = assets[index]
    return PickerBookmark(asset.uri, MediaOrdering.timestamp(asset, mode), index, gridState.firstVisibleItemScrollOffset, scope)
}

private fun pickerDuration(milliseconds: Long): String {
    val seconds = milliseconds.coerceAtLeast(0L) / 1000
    return if (seconds >= 3600) String.format(Locale.US, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    else String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60)
}
