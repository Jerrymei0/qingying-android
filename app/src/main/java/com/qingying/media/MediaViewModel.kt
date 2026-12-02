package com.qingying.media

import android.app.Application
import android.app.PendingIntent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.qingying.media.data.MediaRepository
import com.qingying.media.data.GalleryPreferences
import com.qingying.media.data.RecoveryBin
import com.qingying.media.engine.ExportController
import com.qingying.media.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MediaViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = MediaRepository(application)
    private val galleryPreferences = GalleryPreferences(application)
    private val mutableState = MutableStateFlow(galleryPreferences.initialState())
    val state: StateFlow<MediaUiState> = mutableState.asStateFlow()
    private var galleryAssets = emptyList<MediaAsset>()
    private val importedAssets = linkedMapOf<String, MediaAsset>()
    private val recoveryBin = RecoveryBin(application)
    private val pendingSystemRequest = MutableStateFlow<PendingIntent?>(null)
    val recoverySystemRequest: StateFlow<PendingIntent?> = pendingSystemRequest.asStateFlow()
    private enum class RecoveryOperation { RECYCLE, RESTORE }
    private var recoveryOperation: RecoveryOperation? = null
    private var restoreEntryIds = emptySet<String>()
    private var loadJob: Job? = null
    private var galleryLoading = false
    private var importsInProgress = 0
    private var trashRequestedFor: String? = null
    private var claimedTrashSources = emptyList<String>()
    private var trashPreparationStarted = false
    private var trashUris = emptyList<Uri>()
    private var trashUriBySource = emptyMap<String, Uri>()

    init {
        refreshRecoveryBin()
        viewModelScope.launch {
            ExportController.state.collect { export ->
                val previous = mutableState.value.export
                mutableState.update { it.copy(export = export) }
                if (export.outputUri != null && export.outputUri != previous.outputUri) {
                    refreshGallery(mutableState.value.permissionGranted, mutableState.value.partialAccess)
                }
            }
        }
    }

    fun refreshGallery(granted: Boolean, partial: Boolean = false) {
        loadJob?.cancel()
        galleryLoading = granted || partial
        mutableState.update { it.copy(permissionGranted = granted, partialAccess = partial,
            loading = galleryLoading || importsInProgress > 0) }
        if (!granted && !partial) {
            galleryAssets = emptyList()
            rebuildAssets()
            return
        }
        loadJob = viewModelScope.launch {
            try {
                galleryAssets = repository.gallery()
                galleryLoading = false
                mutableState.update { it.copy(loading = importsInProgress > 0) }
                rebuildAssets()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                galleryLoading = false
                mutableState.update { it.copy(loading = importsInProgress > 0, notice = "读取图库失败：${error.message ?: "请检查照片视频权限"}") }
            }
        }
    }

    fun importUris(uris: List<Uri>) {
        if (mutableState.value.export.running) { notify("请等待当前导出完成后再导入。"); return }
        if (uris.isEmpty()) return
        viewModelScope.launch {
            importsInProgress++
            mutableState.update { it.copy(loading = true) }
            val errors = mutableListOf<String>()
            var count = 0
            var firstImported: MediaAsset? = null
            uris.distinct().forEach { uri ->
                try {
                    val item = repository.inspect(uri)
                    require(item.kind != MediaKind.AUDIO) { "安卓版本仅导入照片与视频，请选择有画面的素材。" }
                    importedAssets[item.uri] = item
                    if (firstImported == null) firstImported = item
                    count++
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { errors += error.message ?: "无法读取此文件" }
            }
            importsInProgress--
            mutableState.update { it.copy(loading = galleryLoading || importsInProgress > 0,
                filter = if (count > 0) AssetFilter.ALL else it.filter,
                album = if (count > 0) null else it.album,
                selectedAlbums = if (count > 0) emptySet() else it.selectedAlbums,
                selected = firstImported ?: it.selected,
                notice = "已导入 $count 项" + if (errors.isEmpty()) "" else "，${errors.size} 项未能读取：${errors.first()}") }
            rebuildAssets()
            galleryPreferences.saveOptions(mutableState.value)
        }
    }

    private fun rebuildAssets() {
        val all = (galleryAssets + importedAssets.values).distinctBy { it.uri }
        mutableState.update { current ->
            val filtered = GalleryFiltering.filter(all, current.selectedAlbums, current.filter)
            current.copy(assets = MediaOrdering.sort(filtered, current.sortMode, current.descending),
                allAssets = MediaOrdering.sort(all, current.sortMode, current.descending),
                albums = all.map { it.album }.filter { it.isNotBlank() }.distinct().sorted())
        }
    }

    fun setSort(mode: SortMode) { mutableState.update { it.copy(sortMode = mode) }; galleryPreferences.saveOptions(mutableState.value); rebuildAssets() }
    fun toggleSortDirection() { mutableState.update { it.copy(descending = !it.descending) }; galleryPreferences.saveOptions(mutableState.value); rebuildAssets() }
    fun setFilter(filter: AssetFilter) { mutableState.update { it.copy(filter = filter) }; galleryPreferences.saveOptions(mutableState.value); rebuildAssets() }
    fun setAlbum(name: String?) = setAlbums(name?.let { setOf(it) } ?: emptySet())
    fun setAlbums(names: Set<String>) { mutableState.update { it.copy(selectedAlbums = names.toSet(), album = names.singleOrNull()) }; galleryPreferences.saveOptions(mutableState.value); rebuildAssets() }
    fun setPickerBookmark(bookmark: PickerBookmark) {
        if (mutableState.value.pickerBookmark == bookmark) return
        mutableState.update { it.copy(pickerBookmark = bookmark) }
        galleryPreferences.saveBookmark(bookmark)
    }
    fun selectAsset(asset: MediaAsset) { mutableState.update { it.copy(selected = asset) } }

    fun addToTimeline(asset: MediaAsset) {
        addToTimelineBatch(listOf(asset))
    }

    fun addToTimelineBatch(assets: List<MediaAsset>): Boolean {
        if (mutableState.value.export.running) { notify("请等待导出完成后再加入素材。"); return false }
        if (assets.isEmpty()) { notify("请先选择照片或视频。"); return false }
        if (assets.any { it.kind == MediaKind.AUDIO }) { notify("安卓版本仅处理照片与视频。"); return false }
        val selected = assets.distinctBy { it.uri }
        val milliseconds = MediaInput.photoDurationMs(mutableState.value.defaultPhotoSeconds) ?: 3000L
        mutableState.update { current -> current.copy(
            timeline = current.timeline + selected.map { TimelineClip(asset = it, imageDurationMs = milliseconds) },
            selected = selected.first(), notice = "已加入 ${selected.size} 项素材，可在拼接序列中调整顺序和照片时长。") }
        return true
    }

    fun removeClip(id: String) {
        if (!mutableState.value.export.running) mutableState.update { it.copy(timeline = it.timeline.filterNot { clip -> clip.id == id }) }
    }

    fun moveClip(from: Int, to: Int) {
        if (mutableState.value.export.running) return
        mutableState.update { state ->
            if (from !in state.timeline.indices || to !in state.timeline.indices) state else {
                val clips = state.timeline.toMutableList()
                clips.add(to, clips.removeAt(from)); state.copy(timeline = clips)
            }
        }
    }

    fun setPhotoSeconds(value: String, clipId: String? = null) {
        if (mutableState.value.export.running) return
        val duration = MediaInput.photoDurationMs(value)
        // Preserve partially typed text in the default field. A clip is changed
        // only when the entire entry describes a valid positive duration.
        mutableState.update { state -> state.copy(defaultPhotoSeconds = value,
            timeline = if (duration == null || clipId == null) state.timeline else state.timeline.map {
                if (it.id == clipId && it.asset.kind == MediaKind.IMAGE) it.copy(imageDurationMs = duration) else it
            }) }
    }

    fun clearTimeline() { if (!mutableState.value.export.running) mutableState.update { it.copy(timeline = emptyList()) } }

    fun exportMontage(shortEdge: Int = 0, fillMode: FillMode = FillMode.BLUR, trashSources: Boolean = false,
        canvasBasis: CanvasBasis = CanvasBasis.VIDEO, canvasScalePercent: Int = 100) {
        val clips = mutableState.value.timeline
        if (clips.isEmpty()) { notify("先把照片或视频加入拼接序列。"); return }
        if (mutableState.value.loading) { notify("请等待素材读取完成。"); return }
        if (canvasScalePercent !in 1..100) { notify("画布缩放比例应在 1%～100% 之间。"); return }
        startExport(ExportRequest(ExportMode.MONTAGE, clips = clips.toList(), targetShortEdge = shortEdge,
            fillMode = fillMode, trashSources = trashSources, canvasBasis = canvasBasis,
            canvasScalePercent = canvasScalePercent))
    }

    fun exportTranscode(shortEdge: Int) {
        val source = selectedVideo() ?: return
        startExport(ExportRequest(ExportMode.TRANSCODE, source = source, targetShortEdge = shortEdge))
    }

    fun exportCut(start: String, end: String, precise: Boolean) {
        val source = selectedVideo() ?: return
        val startMs = MediaInput.timeMs(start)
        val endMs = MediaInput.timeMs(end)
        if (startMs == null || endMs == null || endMs <= startMs || (source.durationMs > 0 && endMs > source.durationMs)) {
            notify("请填写有效起止时间，例如 00:15:00；结束不能超过视频时长。"); return
        }
        startExport(ExportRequest(ExportMode.CUT, source = source, startMs = startMs, endMs = endMs, preciseCut = precise))
    }

    private fun selectedVideo(): MediaAsset? = mutableState.value.selected?.takeIf { it.kind == MediaKind.VIDEO }
        .also { if (it == null) notify("请先在素材库中选择一个视频。"); }

    private fun startExport(request: ExportRequest) {
        if (mutableState.value.export.running) return
        if (mutableState.value.recoveryBusy) { notify("请等待原素材保护或还原完成。"); return }
        trashRequestedFor = null
        claimedTrashSources = emptyList()
        trashPreparationStarted = false
        trashUris = emptyList()
        trashUriBySource = emptyMap()
        runCatching { ExportController.start(getApplication(), request) }
            .onFailure { notify("启动导出失败：${it.message}") }
    }

    fun cancelExport() { ExportController.cancel(getApplication()) }
    fun clearNotice() { mutableState.update { it.copy(notice = null) } }
    private fun notify(message: String) { mutableState.update { it.copy(notice = message) } }

    fun claimTrashRequest(): Boolean {
        val export = mutableState.value.export
        val result = export.outputUri ?: return false
        if (export.running || mutableState.value.recoveryBusy || export.sourceUrisToTrash.isEmpty() || trashRequestedFor == result) return false
        trashRequestedFor = result
        claimedTrashSources = export.sourceUrisToTrash.distinct().toList()
        trashPreparationStarted = false
        mutableState.update { it.copy(recoveryBusy = true, recoveryMessage = "正在准备原素材保护备份…") }
        return true
    }

    fun onOriginalMediaPermissionDenied() {
        claimedTrashSources = emptyList()
        recoveryMessage("成片已保存。未获得原始媒体信息访问权限，未请求移动原素材。", busy = false)
    }

    fun prepareTrashRequest() {
        if (trashPreparationStarted || claimedTrashSources.isEmpty()) return
        trashPreparationStarted = true
        val sources = claimedTrashSources.toList()
        mutableState.update { it.copy(recoveryBusy = true, recoveryMessage = "正在完整备份并校验原素材…") }
        viewModelScope.launch {
            try {
                val mappings = withContext(Dispatchers.IO) {
                    sources.mapNotNull { source -> mediaUri(source)?.let { source to it } }.toMap()
                }
                val supported = mappings.values.distinct()
                require(supported.isNotEmpty()) { "这些来源不支持系统回收，原素材未移动。" }
                require(supported.size <= 2000) { "素材超过单次回收上限，原素材未移动。" }
                val batch = recoveryBin.prepare(supported.map { it.toString() })
                refreshRecoveryList()
                check(batch.entries.size == supported.size) { "保护备份不完整，原素材未移动。" }
                trashUriBySource = mappings
                trashUris = supported
                recoveryOperation = RecoveryOperation.RECYCLE
                val intent = withContext(Dispatchers.IO) {
                    MediaStore.createTrashRequest(getApplication<Application>().contentResolver, supported, true)
                }
                mutableState.update { it.copy(recoveryMessage = "保护备份已校验，等待系统回收确认。") }
                pendingSystemRequest.value = intent
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                recoveryOperation = null
                recoveryMessage("未请求移动原素材：${error.message}", busy = false)
                refreshRecoveryBin()
            }
        }
    }

    fun consumeRecoverySystemRequest(intent: PendingIntent) {
        if (pendingSystemRequest.value == intent) pendingSystemRequest.value = null
    }

    fun onRecoveryLaunchFailed(message: String?) {
        recoveryOperation = null
        claimedTrashSources = emptyList()
        recoveryMessage("系统窗口未能打开，保护备份保留在轻影回收站：${message.orEmpty()}", busy = false)
    }

    fun onTrashResult(approved: Boolean) {
        val operation = recoveryOperation
        recoveryOperation = null
        if (!approved) {
            recoveryMessage("系统操作已取消，保护备份仍保留在轻影回收站。", busy = false)
            return
        }
        if (operation == RecoveryOperation.RESTORE) {
            viewModelScope.launch { restoreBackups(restoreEntryIds) }
        } else if (operation == RecoveryOperation.RECYCLE) {
            viewModelScope.launch {
                try {
                    val statuses = withContext(Dispatchers.IO) { trashUriBySource.mapValues { systemTrashState(it.value) } }
                    val hidden = statuses.filterValues { it != SystemTrashState.VISIBLE }.keys
                    hidden.forEach { importedAssets.remove(it) }
                    galleryAssets = galleryAssets.filterNot { it.uri in hidden }
                    mutableState.update { state -> state.copy(
                        timeline = state.timeline.filterNot { it.asset.uri in hidden },
                        selected = state.selected?.takeUnless { it.uri in hidden }) }
                    val confirmed = statuses.values.count { it == SystemTrashState.TRASHED }
                    val unknown = statuses.values.count { it == SystemTrashState.UNAVAILABLE }
                    val visible = statuses.values.count { it == SystemTrashState.VISIBLE }
                    recoveryMessage("系统确认回收 $confirmed 项。" +
                        (if (unknown > 0) "$unknown 项系统状态无法确认。" else "") +
                        (if (visible > 0) "$visible 项仍在原位置。" else "") +
                        "已校验的保护备份均在轻影回收站，可从右上角还原。", busy = false)
                    rebuildAssets()
                    refreshRecoveryList()
                    refreshGallery(mutableState.value.permissionGranted, mutableState.value.partialAccess)
                } catch (error: Exception) {
                    recoveryMessage("系统状态核对失败，保护备份仍在轻影回收站：${error.message}", busy = false)
                }
            }
        } else {
            recoveryMessage("系统操作已返回，可在轻影回收站检查保护备份。", busy = false)
            refreshRecoveryBin()
        }
    }

    fun refreshRecoveryBin() {
        viewModelScope.launch {
            try { refreshRecoveryList() }
            catch (error: Exception) { recoveryMessage("读取轻影回收站失败：${error.message}") }
        }
    }

    private suspend fun refreshRecoveryList() {
        val entries = recoveryBin.listEntries()
        mutableState.update { it.copy(recoveryEntries = entries) }
    }

    fun restoreRecoveryEntries(ids: Set<String>) {
        if (ids.isEmpty()) return
        if (mutableState.value.recoveryBusy || mutableState.value.export.running) { notify("请等待当前处理完成。"); return }
        mutableState.update { it.copy(recoveryBusy = true, recoveryMessage = "正在准备还原…") }
        viewModelScope.launch {
            try {
                val entries = recoveryBin.listEntries().filter { it.id in ids }
                restoreEntryIds = entries.map { it.id }.toSet()
                val trashed = withContext(Dispatchers.IO) { entries.mapNotNull { entry ->
                    mediaUri(entry.originalUri)?.takeIf { systemTrashState(it) == SystemTrashState.TRASHED }
                }.distinct() }
                if (trashed.isNotEmpty()) {
                    recoveryOperation = RecoveryOperation.RESTORE
                    pendingSystemRequest.value = withContext(Dispatchers.IO) {
                        MediaStore.createTrashRequest(getApplication<Application>().contentResolver, trashed, false)
                    }
                } else restoreBackups(restoreEntryIds)
            } catch (error: Exception) {
                recoveryOperation = null
                recoveryMessage("无法开始还原，保护备份保留：${error.message}", busy = false)
            }
        }
    }

    private suspend fun restoreBackups(ids: Set<String>) {
        var restored = 0
        val errors = mutableListOf<String>()
        try {
            ids.forEach { id ->
                try { recoveryBin.restore(id); restored++ }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { errors += error.message ?: "还原失败" }
            }
            refreshRecoveryList()
            recoveryMessage("已还原 $restored 项。" + (if (errors.isEmpty()) "" else
                "${errors.size} 项未能还原，备份保留：${errors.first()}"), busy = false)
            refreshGallery(mutableState.value.permissionGranted, mutableState.value.partialAccess)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            recoveryMessage("已还原 $restored 项；回收站核对未完成，其余保护备份保留：${error.message}", busy = false)
        } finally {
            mutableState.update { it.copy(recoveryBusy = false) }
        }
    }

    fun clearRecoveryEntries(ids: Set<String>) {
        if (ids.isEmpty()) return
        if (mutableState.value.recoveryBusy || mutableState.value.export.running) { notify("请等待当前处理完成。"); return }
        mutableState.update { it.copy(recoveryBusy = true, recoveryMessage = "正在清除选中的保护备份…") }
        viewModelScope.launch {
            try {
                recoveryBin.deleteEntries(ids)
                refreshRecoveryList()
                recoveryMessage("已清除选中的保护备份。", busy = false)
            } catch (error: Exception) { recoveryMessage("清除备份失败：${error.message}", busy = false) }
        }
    }

    private fun recoveryMessage(message: String, busy: Boolean = mutableState.value.recoveryBusy) {
        mutableState.update { it.copy(recoveryMessage = message, notice = message, recoveryBusy = busy) }
    }

    private fun mediaUri(source: String): Uri? {
        val uri = Uri.parse(source)
        if (uri.scheme != "content") return null
        return if (uri.authority == MediaStore.AUTHORITY) uri
        else runCatching { MediaStore.getMediaUri(getApplication(), uri) }.getOrNull()
    }

    private enum class SystemTrashState { VISIBLE, TRASHED, UNAVAILABLE }
    private fun systemTrashState(uri: Uri): SystemTrashState = runCatching {
        val args = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        getApplication<Application>().contentResolver.query(uri,
            arrayOf(MediaStore.MediaColumns.IS_TRASHED), args, null)?.use { cursor ->
            if (!cursor.moveToFirst() || cursor.isNull(0)) SystemTrashState.UNAVAILABLE
            else if (cursor.getInt(0) == 1) SystemTrashState.TRASHED else SystemTrashState.VISIBLE
        } ?: SystemTrashState.UNAVAILABLE
    }.getOrDefault(SystemTrashState.UNAVAILABLE)
}
