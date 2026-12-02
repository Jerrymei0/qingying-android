@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@file:Suppress("UnsafeOptInUsageError")

package com.qingying.media.ui

import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.qingying.media.MediaViewModel
import com.qingying.media.engine.MediaLayout
import com.qingying.media.model.*
import java.util.Locale
import kotlin.math.abs

private val Backdrop = Color(0xFF10141E)
private val PanelColor = Color(0xFF1A2130)
private val Muted = Color(0xFF99A7BF)
private val Accent = Color(0xFFA5B4FF)
private val SurfaceLine = Color(0xFF303D55)

@Composable
fun QingyingApp(
    model: MediaViewModel,
    requestMediaPermission: () -> Unit,
    importFiles: () -> Unit,
    refreshGallery: () -> Unit,
    runExport: (() -> Unit) -> Unit,
    requestTrash: () -> Unit,
    openOutput: (String) -> Unit,
    shareOutput: (String) -> Unit,
) {
    val state by model.state.collectAsStateWithLifecycle()
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    var pickerSelection by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var recoveryOpen by rememberSaveable { mutableStateOf(false) }
    var showJoinedTimeline by rememberSaveable { mutableStateOf(false) }
    val editorStateHolder = rememberSaveableStateHolder()
    val editorListState = rememberLazyListState()
    // Keep the grid's immediate scroll state while the full-screen picker is closed.
    val pickerGridState = rememberLazyGridState()
    val openPicker = {
        pickerSelection = arrayListOf()
        pickerOpen = true
    }
    val closePicker = {
        pickerOpen = false
        pickerSelection = arrayListOf()
    }
    MaterialTheme(colorScheme = darkColorScheme(
        primary = Accent, onPrimary = Color(0xFF152141), secondary = Color(0xFF93DCC5),
        background = Backdrop, surface = PanelColor, surfaceVariant = Color(0xFF273148),
        onSurface = Color(0xFFF1F4FC), onSurfaceVariant = Muted,
    )) {
        LaunchedEffect(state.export.outputUri, state.export.sourceUrisToTrash) {
            if (!state.export.running && state.export.outputUri != null && state.export.sourceUrisToTrash.isNotEmpty()) requestTrash()
        }
        Surface(Modifier.fillMaxSize(), color = Backdrop) {
            if (pickerOpen) {
                MediaPickerDialog(
                    state = state,
                    gridState = pickerGridState,
                    selectedUris = pickerSelection,
                    onToggle = { uri -> pickerSelection = ArrayList(MediaSelection.toggle(pickerSelection, uri)) },
                    onClear = { pickerSelection = arrayListOf() },
                    onCancel = closePicker,
                    onConfirm = {
                        val chosen = MediaSelection.resolve(pickerSelection, state.allAssets)
                        when {
                            chosen.size != pickerSelection.size -> "部分已选素材暂时不可见，请刷新图库，或清空后重新选择。"
                            !model.addToTimelineBatch(chosen) -> "暂时无法加入素材，请稍后再试。"
                            else -> { showJoinedTimeline = true; closePicker(); null }
                        }
                    },
                    model = model,
                    requestPermission = requestMediaPermission,
                    importFiles = importFiles,
                    refresh = refreshGallery,
                )
            } else {
                editorStateHolder.SaveableStateProvider("editor") {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 14.dp)) {
                    Row(Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("◈  轻影", fontSize = 25.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.width(12.dp))
                        Text(if (state.timeline.isEmpty()) "随手选，轻松剪" else "已加入 ${state.timeline.size} 段素材", color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        TextButton(
                            onClick = { model.refreshRecoveryBin(); recoveryOpen = true },
                            enabled = !state.export.running && !state.recoveryBusy,
                            modifier = Modifier.testTag("open_recovery_bin"),
                        ) {
                            Text(if (state.recoveryEntries.isEmpty()) "回收站" else "回收站 (${state.recoveryEntries.size})", fontSize = 12.sp)
                        }
                    }
                    if (state.notice != null) {
                        Surface(color = Color(0xFF2B3652), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
                            Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(state.notice.orEmpty(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f).padding(vertical = 10.dp))
                                TextButton(onClick = model::clearNotice) { Text("知道了") }
                            }
                        }
                    }
                    ExportProgress(state.export, model::cancelExport, openOutput, shareOutput)
                    BoxWithConstraints(Modifier.weight(1f)) {
                        val availableWidth = maxWidth
                        if (availableWidth >= 840.dp) {
                            val timelineScroll = rememberScrollState()
                            LaunchedEffect(showJoinedTimeline) {
                                if (showJoinedTimeline) {
                                    timelineScroll.scrollTo(0)
                                    showJoinedTimeline = false
                                }
                            }
                            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                Column(Modifier.weight(0.42f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    MaterialLibraryEntry(state, openPicker)
                                    PreviewPane(state.selected, Modifier.fillMaxWidth(), !state.export.running)
                                    Spacer(Modifier.height(12.dp))
                                }
                                Column(Modifier.weight(0.58f).verticalScroll(timelineScroll), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    TimelinePane(state, model, runExport)
                                    ToolsPane(state, model, runExport)
                                    Spacer(Modifier.height(12.dp))
                                }
                            }
                        } else {
                            LaunchedEffect(showJoinedTimeline) {
                                if (showJoinedTimeline) {
                                    editorListState.scrollToItem(0)
                                    showJoinedTimeline = false
                                }
                            }
                            LazyColumn(Modifier.fillMaxSize(), state = editorListState, verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 22.dp)) {
                                item { MaterialLibraryEntry(state, openPicker) }
                                item { TimelinePane(state, model, runExport) }
                                if (state.selected != null) item { PreviewPane(state.selected, Modifier.fillMaxWidth(), !state.export.running) }
                                item { ToolsPane(state, model, runExport) }
                            }
                        }
                    }
                }
                }
            }
        }
        if (recoveryOpen) {
            RecoveryBinDialog(
                entries = state.recoveryEntries,
                busy = state.recoveryBusy,
                message = state.recoveryMessage,
                onDismiss = { recoveryOpen = false },
                onRestore = model::restoreRecoveryEntries,
                onClear = model::clearRecoveryEntries,
            )
        }
    }
}

@Composable
private fun MaterialLibraryEntry(state: MediaUiState, openPicker: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("open_media_picker")
            .clickable(enabled = !state.export.running, onClick = openPicker),
        color = PanelColor, shape = RoundedCornerShape(17.dp), border = BorderStroke(1.dp, SurfaceLine),
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(if (state.timeline.isEmpty()) "选择素材" else "继续添加素材", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Text("图库 ${state.allAssets.size} 项 · 已加入 ${state.timeline.size} 项", color = Muted, fontSize = 11.sp)
            }
            Text("＋", fontSize = 26.sp, color = if (state.export.running) Muted else Accent)
        }
    }
}

@Composable
private fun Section(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier, shape = RoundedCornerShape(17.dp), color = PanelColor, border = BorderStroke(1.dp, SurfaceLine)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            content()
        }
    }
}

@Composable
private fun ExportProgress(export: ExportState, cancel: () -> Unit, open: (String) -> Unit, share: (String) -> Unit) {
    if (!export.running && export.outputUri == null && export.error == null) return
    Surface(color = Color(0xFF222D45), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(export.error ?: export.message.ifBlank { if (export.running) "正在处理媒体…" else "成片已保存" },
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                if (export.running) TextButton(onClick = cancel) { Text("取消") }
                else export.outputUri?.let { uri ->
                    TextButton(onClick = { open(uri) }) { Text("播放") }
                    TextButton(onClick = { share(uri) }) { Text("分享") }
                }
            }
            if (export.running) {
                LinearProgressIndicator(progress = { export.progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                Text("${(export.progress.coerceIn(0f, 1f) * 100).toInt()}% · 切到后台后仍会继续处理", fontSize = 11.sp, color = Muted)
            }
        }
    }
}

@Composable
private fun PreviewPane(asset: MediaAsset?, modifier: Modifier = Modifier, previewEnabled: Boolean = true) {
    Section("素材预览", modifier) {
        if (asset == null) {
            Box(Modifier.fillMaxWidth().height(140.dp).background(Color(0xFF0D121C), RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
                Text("选一张照片或一段视频，开始创作", color = Muted, fontSize = 12.sp)
            }
        } else {
            if (asset.kind == MediaKind.IMAGE) MediaThumbnail(asset, Modifier.fillMaxWidth().height(200.dp).clip(RoundedCornerShape(10.dp)), large = true, fit = true)
            else if (previewEnabled) VideoPlayer(asset.uri, Modifier.fillMaxWidth().height(210.dp))
            else Box(Modifier.fillMaxWidth().height(130.dp), contentAlignment = Alignment.Center) {
                Text("正在导出，预览稍后恢复", color = Muted, fontSize = 12.sp)
            }
            Text(asset.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
            Text(buildString {
                if (asset.width > 0) append("${asset.width} × ${asset.height}  ·  ")
                append(if (asset.kind == MediaKind.IMAGE) "照片" else clock(asset.durationMs))
            }, color = Muted, fontSize = 11.sp)
        }
    }
}

@Composable
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun VideoPlayer(uri: String, modifier: Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val player = remember(context) { ExoPlayer.Builder(context).build() }
    var playbackError by remember(uri) { mutableStateOf<String?>(null) }
    LaunchedEffect(uri) {
        playbackError = null
        runCatching { player.setMediaItem(MediaItem.fromUri(uri)); player.prepare(); player.playWhenReady = false }
            .onFailure { playbackError = it.message ?: "读取媒体失败" }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    DisposableEffect(player, uri) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                playbackError = error.message ?: error.errorCodeName
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    DisposableEffect(player, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) player.pause() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    Column(modifier.clip(RoundedCornerShape(10.dp))) {
        AndroidView(factory = { PlayerView(it).apply { this.player = player; useController = true } },
            update = { it.player = player }, modifier = Modifier.fillMaxWidth().weight(1f))
        playbackError?.let { error ->
            Text("此素材暂无法预览，可尝试转码／导出。\n${error.take(160)}",
                color = Color(0xFFFFCCB5), fontSize = 11.sp, maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().background(Color(0xFF3A2B30)).padding(8.dp))
        }
    }
}

@Composable
private fun ToolsPane(state: MediaUiState, model: MediaViewModel, runExport: (() -> Unit) -> Unit) {
    var selected by rememberSaveable { mutableIntStateOf(0) }
    Section("处理工具", Modifier.fillMaxWidth()) {
        val tabs = listOf("混剪", "压缩", "截取")
        ScrollableTabRow(selectedTabIndex = selected, edgePadding = 0.dp, containerColor = Color.Transparent) {
            tabs.forEachIndexed { index, title -> Tab(selected == index, onClick = {
                selected = index
            }, text = { Text(title, fontSize = 12.sp) }) }
        }
        when (selected) {
            0 -> Text("把照片与视频加入拼接序列，再调整顺序。可选择跟随最大视频或照片，并按比例缩小画布；主体完整显示，空余区域用同一画面虚化填充。", color = Muted, fontSize = 12.sp)
            1 -> {
                var height by rememberSaveable { mutableIntStateOf(480) }
                Text("让大视频轻一点", fontWeight = FontWeight.Medium)
                Choice(resolutionLabel(height), resolutionChoices(), { height = it }, Modifier.fillMaxWidth())
                Text("使用设备支持的 H.264 编码输出 MP4；保留比例。", color = Muted, fontSize = 11.sp)
                Button(onClick = { runExport { model.exportTranscode(height) } }, enabled = !state.export.running && state.selected?.kind == MediaKind.VIDEO, modifier = Modifier.fillMaxWidth()) { Text("压缩并导出 MP4") }
                if (state.selected?.kind != MediaKind.VIDEO) Text("先加入视频，或在拼接序列中点选一个视频。", color = Muted, fontSize = 11.sp)
            }
            else -> CutTool(state, model, runExport)
        }
    }
}

@Composable
private fun CutTool(state: MediaUiState, model: MediaViewModel, runExport: (() -> Unit) -> Unit) {
    val source = state.selected
    var start by rememberSaveable(source?.uri) { mutableStateOf("00:00:00") }
    var end by rememberSaveable(source?.uri) { mutableStateOf(clock(source?.durationMs ?: 0)) }
    var precise by rememberSaveable { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(start, { start = it }, label = { Text("开始") }, singleLine = true, modifier = Modifier.weight(1f))
        OutlinedTextField(end, { end = it }, label = { Text("结束") }, singleLine = true, modifier = Modifier.weight(1f))
    }
    TextButton(onClick = { start = clock(((source?.durationMs ?: 0) - 900_000).coerceAtLeast(0)); end = clock(source?.durationMs ?: 0) }, enabled = source?.kind == MediaKind.VIDEO) { Text("选取最后 15 分钟") }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(precise, { precise = it }, enabled = !state.export.running)
        Text("精确边界（需要重新编码）", fontSize = 12.sp)
    }
    Text(if (precise) "按指定时间截取，处理时间取决于片段长度。" else "快速模式复制原始编码，起点受关键帧影响，可能略微提前。", color = Muted, fontSize = 11.sp)
    Button(onClick = { runExport { model.exportCut(start, end, precise) } }, enabled = !state.export.running && source?.kind == MediaKind.VIDEO, modifier = Modifier.fillMaxWidth()) { Text("截取并导出 MP4") }
}

@Composable
private fun TimelinePane(state: MediaUiState, model: MediaViewModel, runExport: (() -> Unit) -> Unit) {
    var activeId by rememberSaveable { mutableStateOf<String?>(null) }
    var shortEdge by rememberSaveable { mutableIntStateOf(0) }
    var canvasBasis by rememberSaveable { mutableStateOf(CanvasBasis.VIDEO) }
    var canvasScale by rememberSaveable { mutableStateOf("100") }
    var fill by rememberSaveable { mutableStateOf(FillMode.BLUR) }
    var trash by rememberSaveable { mutableStateOf(false) }
    var draggingId by remember { mutableStateOf<String?>(null) }
    var dragDistance by remember { mutableFloatStateOf(0f) }
    val currentClips by rememberUpdatedState(state.timeline)
    val cardWidthPx = with(LocalDensity.current) { 134.dp.toPx() }
    val selected = state.timeline.find { it.id == activeId }
    val selectedPhoto = selected?.takeIf { it.asset.kind == MediaKind.IMAGE }
    val scalePercent = canvasScale.trim().toIntOrNull()?.takeIf { it in 1..100 }
    val canvasPreview = remember(state.timeline, canvasBasis, scalePercent, shortEdge) {
        if (state.timeline.isEmpty() || scalePercent == null) null
        else runCatching { MediaLayout.canvas(state.timeline, canvasBasis, scalePercent, shortEdge) }.getOrNull()
    }
    // Keep the editing draft independent of ViewModel updates. In particular,
    // typing "1." must not be reformatted to "1" before the next digit arrives.
    var seconds by rememberSaveable(selectedPhoto?.id) {
        mutableStateOf(selectedPhoto?.imageDurationMs?.let { (it / 1000.0).compact() } ?: state.defaultPhotoSeconds)
    }
    LaunchedEffect(state.export.running) { if (!state.export.running) trash = false }
    Section("拼接序列", Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${state.timeline.size} 段 · ${clock(state.timeline.sumOf { if (it.asset.kind == MediaKind.IMAGE) it.imageDurationMs else it.asset.durationMs })}", color = Muted, fontSize = 11.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = model::clearTimeline, enabled = !state.export.running && state.timeline.isNotEmpty()) { Text("清空") }
        }
        if (state.timeline.isEmpty()) {
            Box(Modifier.fillMaxWidth().height(105.dp).background(Color(0xFF111A2B), RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
                Text("打开素材库，选择照片或视频\n长按片段可拖动排序", color = Muted, fontSize = 12.sp)
            }
        } else LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 4.dp)) {
            itemsIndexed(state.timeline, key = { _, clip -> clip.id }) { index, clip ->
                Surface(shape = RoundedCornerShape(11.dp), color = if (activeId == clip.id) Color(0xFF314366) else Color(0xFF121B2B),
                    border = if (activeId == clip.id) BorderStroke(1.dp, Accent) else null,
                    modifier = Modifier.width(124.dp).graphicsLayer { translationX = if (draggingId == clip.id) dragDistance else 0f }
                        .pointerInput(clip.id, state.export.running) {
                            if (!state.export.running) detectDragGesturesAfterLongPress(
                                onDragStart = { draggingId = clip.id; activeId = clip.id; dragDistance = 0f },
                                onDrag = { change, amount ->
                                    change.consume(); dragDistance += amount.x
                                    if (abs(dragDistance) > cardWidthPx * 0.6f) {
                                        val from = currentClips.indexOfFirst { it.id == clip.id }
                                        val to = (from + if (dragDistance > 0) 1 else -1).coerceIn(0, currentClips.lastIndex)
                                        if (from >= 0 && from != to) { model.moveClip(from, to); dragDistance = 0f }
                                    }
                                },
                                onDragEnd = { draggingId = null; dragDistance = 0f },
                                onDragCancel = { draggingId = null; dragDistance = 0f },
                            )
                        }.clickable(enabled = !state.export.running) { activeId = clip.id; model.selectAsset(clip.asset) }) {
                    Column {
                        MediaThumbnail(clip.asset, Modifier.fillMaxWidth().height(70.dp))
                        Text(clip.asset.name, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(5.dp))
                        Text(if (clip.asset.kind == MediaKind.IMAGE) "${(clip.imageDurationMs / 1000.0).compact()} 秒" else clock(clip.asset.durationMs), color = Muted, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 5.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            TinyButton("‹", !state.export.running && index > 0) { model.moveClip(index, index - 1) }
                            TinyButton("×", !state.export.running) { model.removeClip(clip.id) }
                            TinyButton("›", !state.export.running && index < state.timeline.lastIndex) { model.moveClip(index, index + 1) }
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (selectedPhoto != null) "这张照片秒数" else "新照片默认秒数", color = Muted, fontSize = 11.sp, modifier = Modifier.weight(1f))
            TinyButton("−", !state.export.running) {
                seconds = ((seconds.toDoubleOrNull() ?: 3.0) - 1).coerceIn(0.1, 3600.0).compact()
                model.setPhotoSeconds(seconds, selectedPhoto?.id)
            }
            OutlinedTextField(seconds, { value ->
                seconds = value
                value.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.1..3600.0 }?.let { model.setPhotoSeconds(value, selectedPhoto?.id) }
            }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                enabled = !state.export.running, modifier = Modifier.width(88.dp), textStyle = MaterialTheme.typography.bodySmall)
            TinyButton("＋", !state.export.running) {
                seconds = ((seconds.toDoubleOrNull() ?: 3.0) + 1).coerceIn(0.1, 3600.0).compact()
                model.setPhotoSeconds(seconds, selectedPhoto?.id)
            }
        }
        Text("画布与尺寸", fontWeight = FontWeight.Medium, fontSize = 12.sp)
        Choice(canvasBasisLabel(canvasBasis), CanvasBasis.entries.map { it to canvasBasisLabel(it) },
            { canvasBasis = it }, Modifier.fillMaxWidth().testTag("montage_canvas_basis"), enabled = !state.export.running)
        Text(when (canvasBasis) {
            CanvasBasis.VIDEO -> "以最大视频为基准；没有视频时采用最大照片。"
            CanvasBasis.PHOTO -> "以最大照片为基准；没有照片时采用最大视频。"
            CanvasBasis.ALL -> "比较所有照片和视频，采用像素总数最大的素材。"
        }, color = Muted, fontSize = 10.sp)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = canvasScale,
                onValueChange = { canvasScale = it.removeSuffix("%").trim() },
                label = { Text("缩放 %") },
                singleLine = true,
                isError = canvasScale.isNotBlank() && scalePercent == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                enabled = !state.export.running,
                modifier = Modifier.width(100.dp).testTag("montage_canvas_scale"),
                textStyle = MaterialTheme.typography.bodySmall,
            )
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                listOf(100, 75, 50, 25).forEach { percent ->
                    FilterChip(
                        selected = scalePercent == percent,
                        onClick = { canvasScale = percent.toString() },
                        enabled = !state.export.running,
                        label = { Text("$percent%", fontSize = 11.sp) },
                    )
                }
            }
        }
        Text(
            if (scalePercent == null) "请输入 1～100 的整数，宽高会按相同比例缩小。"
            else canvasPreview?.let { "预计画布 ${it.width} × ${it.height} · 缩放 $scalePercent%" +
                if (shortEdge > 0) " · 另受 ${shortEdge}P 上限限制" else "" }
                ?: "按相同比例缩小宽高，例如 50% 会将宽、高各减半。",
            color = if (scalePercent == null) MaterialTheme.colorScheme.error else Muted,
            fontSize = 11.sp,
            modifier = Modifier.testTag("montage_canvas_dimensions"),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Choice(if (shortEdge == 0) "不限尺寸" else "上限 ${resolutionLabel(shortEdge)}",
                resolutionChoices().map { if (it.first == 0) 0 to "不限尺寸" else it },
                { shortEdge = it }, Modifier.weight(1f), enabled = !state.export.running)
            Choice(fillLabel(fill), FillMode.entries.map { it to fillLabel(it) }, { fill = it }, Modifier.weight(1f), enabled = !state.export.running)
        }
        Text("分辨率上限只会进一步缩小，不会放大；最终尺寸受设备编码能力限制。", color = Muted, fontSize = 10.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(trash, { trash = it }, enabled = !state.export.running)
            Column(Modifier.weight(1f)) {
                Text("成功后回收原素材", fontSize = 12.sp)
                Text("导出后先备份到轻影回收站，再请求系统回收", color = Muted, fontSize = 10.sp)
                Text("首次可能需允许读取照片原始信息", color = Muted, fontSize = 10.sp)
            }
        }
        Button(onClick = {
            val parsed = seconds.toDoubleOrNull()
            model.setPhotoSeconds(seconds, selectedPhoto?.id)
            if (parsed != null && parsed.isFinite() && parsed in 0.1..3600.0 && scalePercent != null) {
                runExport { model.exportMontage(shortEdge, fill, trash, canvasBasis, scalePercent) }
            }
        }, enabled = !state.export.running && state.timeline.isNotEmpty() && scalePercent != null, modifier = Modifier.fillMaxWidth()) { Text("导出拼接 MP4") }
    }
}

@Composable
private fun TinyButton(text: String, enabled: Boolean, click: () -> Unit) {
    TextButton(onClick = click, enabled = enabled, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(35.dp)) { Text(text, fontSize = 17.sp) }
}

@Composable
internal fun <T> Choice(label: String, choices: List<Pair<T, String>>, select: (T) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled && choices.isNotEmpty(), shape = RoundedCornerShape(9.dp),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp), modifier = Modifier.fillMaxWidth()) {
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 11.sp, modifier = Modifier.weight(1f))
            Text(" ▾", fontSize = 10.sp)
        }
        DropdownMenu(expanded, { expanded = false }) {
            choices.forEach { (value, title) -> DropdownMenuItem(text = { Text(title, fontSize = 13.sp) }, onClick = { expanded = false; select(value) }) }
        }
    }
}

internal fun sortLabel(sort: SortMode) = when (sort) { SortMode.TAKEN -> "拍摄时间"; SortMode.MODIFIED -> "修改时间"; SortMode.ADDED -> "添加／导入时间" }
private fun fillLabel(fill: FillMode) = when (fill) { FillMode.BLUR -> "模糊背景"; FillMode.BLACK -> "留黑边"; FillMode.CROP -> "裁切铺满" }
private fun canvasBasisLabel(basis: CanvasBasis) = when (basis) {
    CanvasBasis.VIDEO -> "跟随最大视频"
    CanvasBasis.PHOTO -> "跟随最大照片"
    CanvasBasis.ALL -> "跟随最大素材"
}
private fun resolutionLabel(height: Int) = if (height == 0) "原始尺寸" else "${height}P"
private fun resolutionChoices() = listOf(0 to "原始尺寸", 480 to "480P · 更小文件", 720 to "720P", 1080 to "1080P", 2160 to "4K · 2160P")
private fun Double.compact() = String.format(Locale.US, "%.2f", this).trimEnd('0').trimEnd('.')
private fun clock(milliseconds: Long): String {
    val seconds = milliseconds.coerceAtLeast(0) / 1000
    return String.format(Locale.US, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
}
