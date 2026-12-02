@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class, androidx.media3.common.util.ExperimentalApi::class)

package com.qingying.media.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.Clock
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.TransformationRequest
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.qingying.media.model.ExportMode
import com.qingying.media.model.ExportRequest
import com.qingying.media.model.ExportState
import com.qingying.media.model.FillMode
import com.qingying.media.model.MediaAsset
import com.qingying.media.model.MediaKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

/** A real foreground media-processing service; no Activity or screen must remain open. */
class ExportService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var transformer: Transformer? = null
    private var workFile: File? = null
    @Volatile private var pendingUri: Uri? = null
    @Volatile private var publishedUri: Uri? = null
    private var compatibilityNote = ""
    private var timingNote = ""
    private var sourceTimelines = emptyMap<String, MediaTimeline>()
    private val diagnostics = StringBuilder()
    private var sourceSignatures = emptyMap<String, SourceSignature>()
    private var terminalState: ExportState? = null
    private var cancelSignal = AtomicBoolean(false)
    private val progressLock = Any()
    private var lastProgressAt = 0L
    private var lastProgressMessage = ""
    private var request: ExportRequest? = null
    private val handler = Handler(Looper.getMainLooper())
    private val progressHolder = ProgressHolder()
    private val progressPoll = object : Runnable {
        override fun run() {
            val active = transformer ?: return
            if (!ExportController.state.value.running) return
            runCatching {
                if (active.getProgress(progressHolder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    updateProgress(progressHolder.progress / 100f * .94f, "正在硬件处理媒体…")
                }
            }
            handler.postDelayed(this, 350)
        }
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "媒体导出", NotificationManager.IMPORTANCE_LOW).apply {
                description = "转码、截取与照片视频混剪的处理进度"
            })
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancelSignal.set(true)
            transformer?.cancel()
            job?.cancel(CancellationException("任务已取消，原素材保留。"))
            if (job == null) finishService()
            return START_NOT_STICKY
        }
        if (job?.isActive == true) return START_NOT_STICKY
        val next = ExportController.takeRequest()
        if (next == null) { stopSelf(); return START_NOT_STICKY }
        request = next
        cancelSignal = ExportController.cancelled
        publishedUri = null
        pendingUri = null
        compatibilityNote = ""
        timingNote = ""
        sourceTimelines = emptyMap()
        synchronized(diagnostics) { diagnostics.setLength(0) }
        diagnostic("${Date()} mode=${next.mode} clips=${next.clips.size} trash=${next.trashSources}")
        sourceSignatures = emptyMap()
        terminalState = null
        val initial = notification("正在准备导出…", 0)
        try {
            if (Build.VERSION.SDK_INT >= 35) {
                startForeground(NOTIFICATION_ID, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
            } else {
                startForeground(NOTIFICATION_ID, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }
        } catch (error: Exception) {
            terminalState = ExportState(message = "无法启动后台处理，原素材保留。", error = friendlyError(error))
            finishService()
            return START_NOT_STICKY
        }
        job = scope.launch {
            try {
                execute(next)
                terminalState = completedState(next, requireNotNull(publishedUri))
            } catch (cancelled: CancellationException) {
                terminalState = if (publishedUri != null) completedState(next, publishedUri!!, preserveSources = true)
                else ExportState(message = "任务已取消，原素材保留。")
            } catch (error: Exception) {
                Log.e(TAG, "媒体导出失败", error)
                diagnostic("FAILED ${error.javaClass.simpleName}: ${error.message}")
                terminalState = if (publishedUri != null) completedState(next, publishedUri!!, preserveSources = true)
                else ExportState(
                    message = "处理失败，原素材保留。",
                    error = friendlyError(error))
            } finally {
                handler.removeCallbacks(progressPoll)
                transformer = null
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    runCatching {
                        File(filesDir, "export-diagnostics").apply { mkdirs() }
                            .resolve("latest.txt").writeText(synchronized(diagnostics) { diagnostics.toString() })
                    }
                    pendingUri?.let { runCatching { contentResolver.delete(it, null, null) } }
                    pendingUri = null
                    workFile?.let { runCatching { it.delete() } }
                    workFile = null
                }
                finishService()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun execute(task: ExportRequest) {
        checkCancelled()
        if (task.trashSources && task.mode == ExportMode.MONTAGE) {
            sourceSignatures = withContext(Dispatchers.IO) {
                task.clips.map { it.asset.uri }.distinct().mapNotNull { uri ->
                    sourceSignature(uri)?.let { uri to it }
                }.toMap()
            }
        }
        val directory = File(cacheDir, "exports").apply { mkdirs() }
        val partial = File(directory, "${UUID.randomUUID()}.partial.mp4")
        workFile = partial
        val prepared = if (task.mode == ExportMode.MONTAGE || task.mode == ExportMode.TRANSCODE) {
            withContext(Dispatchers.IO) { prepareTimelines(task) }
        } else task
        when (prepared.mode) {
            ExportMode.CUT -> {
                val source = requireVideo(prepared.source)
                require(prepared.startMs >= 0 && prepared.endMs > prepared.startMs &&
                    (source.durationMs <= 0 || prepared.endMs <= source.durationMs + 100)) { "截取时间超出视频范围。" }
                if (prepared.preciseCut) transform(prepared, partial)
                else withContext(Dispatchers.IO) {
                    NativeMp4.trim(this@ExportService, source.uri, partial,
                        prepared.startMs, prepared.endMs, cancelSignal) {
                        updateProgress(it * .94f, "正在快速无损截取（按关键帧定位）…")
                    }
                }
            }
            ExportMode.TRANSCODE -> { requireVideo(prepared.source); transform(prepared, partial) }
            ExportMode.MONTAGE -> {
                require(prepared.clips.isNotEmpty()) { "请先加入照片或视频。" }
                MediaLayout.expectedDurationMs(prepared.clips)
                transform(prepared, partial)
            }
        }
        checkCancelled()
        withContext(Dispatchers.IO) {
            validateOutput(partial, prepared)
            checkCancelled()
            publish(partial, prepared)
        }
    }

    private fun prepareTimelines(task: ExportRequest): ExportRequest {
        val sources = when (task.mode) {
            ExportMode.MONTAGE -> task.clips.map { it.asset }.filter { it.kind == MediaKind.VIDEO }
            else -> listOf(requireVideo(task.source))
        }.distinctBy { it.uri }
        val inspected = linkedMapOf<String, MediaTimeline>()
        sources.forEachIndexed { index, asset ->
            checkCancelled()
            updateProgress(.01f, "正在核对素材时间戳 ${index + 1}/${sources.size}（不解码）…")
            val timeline = try {
                MediaTimelineProbe.read(this, Uri.parse(asset.uri), ::checkCancelled)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                throw IllegalArgumentException("无法检查素材 ${asset.name}（${error.javaClass.simpleName}）：${error.message}", error)
            }
            inspected[asset.uri] = timeline
            diagnostic("SOURCE ${asset.name} catalogMs=${asset.durationMs} timeline=$timeline")
            if (task.trashSources && !SourceDurationSafety.canRecycle(timeline)) {
                sourceSignatures = sourceSignatures - asset.uri
                diagnostic("KEEP_SOURCE ${asset.name}: declared duration has an unconfirmed tail or is unknown")
            }
        }
        sourceTimelines = inspected
        val correctedCount = sources.count { asset ->
            abs(asset.durationMs - (inspected.getValue(asset.uri).durationUs + 500) / 1000) > 500
        }
        if (correctedCount > 0) timingNote = "已按实际采样时间修正 $correctedCount 段素材的时长。"
        fun measured(asset: MediaAsset): MediaAsset = inspected[asset.uri]?.let {
            asset.copy(durationMs = (it.durationUs + 500) / 1000)
        } ?: asset
        val prepared = task.copy(
            clips = task.clips.map { clip ->
                diagnostic("CLIP ${clip.asset.name} kind=${clip.asset.kind} photoMs=${clip.imageDurationMs}")
                clip.copy(asset = measured(clip.asset))
            },
            source = task.source?.let(::measured),
        )
        if (task.mode == ExportMode.MONTAGE) diagnostic("EXPECTED ms=${MediaLayout.expectedDurationMs(prepared.clips)}")
        return prepared
    }

    private suspend fun transform(task: ExportRequest, partial: File) {
        val target = when (task.mode) {
            ExportMode.MONTAGE -> MediaLayout.canvas(task.clips, task.canvasBasis,
                task.canvasScalePercent, task.targetShortEdge)
            else -> {
                val source = requireVideo(task.source)
                val dimensions = if (source.width > 0 && source.height > 0) VideoSize(source.width, source.height)
                    else withContext(Dispatchers.IO) { sourceSize(source.uri) }
                MediaLayout.resize(dimensions, task.targetShortEdge, allowUpscale = false)
            }
        }
        val supported = withContext(Dispatchers.Default) { supportedSize(target) }
        if (supported != target) compatibilityNote = "设备编码限制，已使用 ${supported.width}×${supported.height} 兼容尺寸。"
        diagnostic("CANVAS requested=$target supported=$supported")
        val composition = if (task.mode == ExportMode.MONTAGE) {
            val items = task.clips.map { clip ->
                require(clip.asset.kind != MediaKind.AUDIO) { "拼接区仅支持视频和照片。" }
                val media = MediaItem.Builder().setUri(clip.asset.uri).apply {
                    if (clip.asset.kind == MediaKind.IMAGE) {
                        setImageDurationMs(clip.imageDurationMs)
                        setMimeType(clip.asset.mimeType.ifBlank { "image/*" })
                    }
                }.build()
                EditedMediaItem.Builder(media).setFrameRate(ExportEncodingPolicy.OUTPUT_FRAME_RATE)
                    .setEffects(itemEffects(supported, task.fillMode)).build()
            }
            Composition.Builder(EditedMediaItemSequence.withAudioAndVideoFrom(items))
                .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL).build()
        } else {
            val source = requireVideo(task.source)
            val media = MediaItem.Builder().setUri(source.uri).apply {
                if (task.mode == ExportMode.CUT) setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder().setStartPositionMs(task.startMs)
                        .setEndPositionMs(task.endMs).build())
            }.build()
            val item = EditedMediaItem.Builder(media).setEffects(itemEffects(supported, FillMode.BLACK)).build()
            Composition.Builder(EditedMediaItemSequence.withAudioAndVideoFrom(listOf(item)))
                .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL).build()
        }
        suspendCancellableCoroutine<Unit> { continuation ->
            val encoder = DefaultEncoderFactory.Builder(this).setEnableFallback(true).apply {
                if (task.mode == ExportMode.MONTAGE) {
                    val bitrate = ExportEncodingPolicy.videoBitrate(supported)
                    setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).build())
                    setRequestedAudioEncoderSettings(AudioEncoderSettings.Builder()
                        .setBitrate(ExportEncodingPolicy.AUDIO_BITRATE).build())
                    diagnostic("ENCODING requestedVideoBitrate=$bitrate requestedAudioBitrate=${ExportEncodingPolicy.AUDIO_BITRATE}")
                }
            }.build()
            val builder = Transformer.Builder(this)
                .setLooper(Looper.getMainLooper())
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setUsePlatformDiagnostics(false)
                .setEncoderFactory(encoder)
            if (sourceTimelines.isNotEmpty()) {
                val mediaSources = DefaultMediaSourceFactory(this, DurationCorrectingExtractorsFactory(
                    sourceTimelines.mapValues { it.value.durationUs }))
                    .setEnableClippingInMediaPeriod(true)
                val options = BitmapFactory.Options().apply {
                    inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
                }
                val bitmapLoader = DataSourceBitmapLoader.Builder(this)
                    .setBitmapFactoryOptions(options)
                    .setMaximumOutputDimension(MAX_PHOTO_DECODE_DIMENSION).build()
                builder.setAssetLoaderFactory(DefaultAssetLoaderFactory(this,
                    DefaultDecoderFactory.Builder(this).build(), Clock.DEFAULT, mediaSources, bitmapLoader))
            }
            val instance = builder
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        handler.removeCallbacks(progressPoll)
                        diagnostic("TRANSFORMER durationMs=${exportResult.approximateDurationMs} " +
                            "videoFrames=${exportResult.videoFrameCount} " +
                            "videoEncoder=${exportResult.videoEncoderName} audioEncoder=${exportResult.audioEncoderName} " +
                            "averageVideoBitrate=${exportResult.averageVideoBitrate} averageAudioBitrate=${exportResult.averageAudioBitrate}")
                        if (continuation.isActive) continuation.resume(Unit)
                    }

                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        handler.removeCallbacks(progressPoll)
                        diagnostic("TRANSFORMER_ERROR ${exportException.message}")
                        if (continuation.isActive) continuation.resumeWithException(exportException)
                    }

                    override fun onFallbackApplied(composition: Composition, originalTransformationRequest: TransformationRequest,
                        fallbackTransformationRequest: TransformationRequest) {
                        compatibilityNote = "设备已自动使用兼容编码设置，最终尺寸以成片信息为准。"
                    }
                }).build()
            transformer = instance
            continuation.invokeOnCancellation {
                handler.post { runCatching { instance.cancel() } }
            }
            try {
                instance.start(composition, partial.absolutePath)
                handler.post(progressPoll)
            } catch (error: Exception) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }
    }

    private fun itemEffects(output: VideoSize, fill: FillMode): Effects {
        val sampleRate = SonicAudioProcessor().apply { setOutputSampleRateHz(48_000) }
        return Effects(listOf(sampleRate), listOf(BlurFitEffect(output, fill)))
    }

    private fun supportedSize(requested: VideoSize): VideoSize {
        val caps = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
            it.isEncoder && it.supportedTypes.any { type -> type.equals("video/avc", true) }
        }.sortedByDescending { it.isHardwareAccelerated }.mapNotNull { codec ->
            runCatching { codec.getCapabilitiesForType("video/avc").videoCapabilities }.getOrNull()
        }
        require(caps.isNotEmpty()) { "此设备没有可用的 H.264 编码器。" }
        fun supported(size: VideoSize): Boolean = caps.any {
            runCatching { it.isSizeSupported(size.width, size.height) || it.isSizeSupported(size.height, size.width) }.getOrDefault(false)
        }
        if (supported(requested)) return requested
        for (short in listOf(2160, 1440, 1080, 720, 480)) {
            if (short >= requested.shortEdge) continue
            val candidate = MediaLayout.resize(requested, short)
            if (supported(candidate)) return candidate
        }
        error("设备编码器不支持此画布尺寸，请调整缩放比例或分辨率上限。")
    }

    private fun sourceSize(uri: String): VideoSize {
        val metadata = MediaMetadataRetriever()
        try {
            metadata.setDataSource(this, Uri.parse(uri))
            var width = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var height = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rotation % 180 != 0) { val old = width; width = height; height = old }
            require(width > 0 && height > 0) { "无法读取视频分辨率。" }
            return VideoSize(width, height)
        } finally { metadata.release() }
    }

    private fun validateOutput(file: File, task: ExportRequest) {
        updateProgress(.95f, "正在校验成片…")
        require(file.isFile && file.length() > 1024) { "没有生成有效的成片。" }
        if (task.mode == ExportMode.CUT && !task.preciseCut) {
            // Fast trim keeps its seek-and-copy path, including validation without
            // another full sample pass over a potentially hour-long selection.
            val extractor = NativeMp4.open(this, Uri.fromFile(file).toString())
            try {
                require(NativeMp4.findTrack(extractor, "video/") >= 0) { "成片缺少视频轨道，未保存成片，原素材保留。" }
            } finally { extractor.release() }
            val metadata = MediaMetadataRetriever()
            try {
                metadata.setDataSource(file.absolutePath)
                val duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                require(duration > 0) { "成片时长无效，未保存成片，原素材保留。" }
                diagnostic("OUTPUT fastTrim durationMs=$duration bytes=${file.length()}")
            } finally { metadata.release() }
            return
        }
        val measured = MediaTimelineProbe.read(this, Uri.fromFile(file), ::checkCancelled)
        diagnostic("OUTPUT $measured bytes=${file.length()}")
        val expected = when (task.mode) {
            ExportMode.MONTAGE -> MediaLayout.expectedDurationMs(task.clips)
            ExportMode.CUT -> task.endMs - task.startMs
            ExportMode.TRANSCODE -> sourceTimelines[requireNotNull(task.source).uri]?.let { (it.videoUs + 500) / 1000 }
                ?: requireNotNull(task.source).durationMs
        }
        val audioMs = measured.audioUs?.let { (it + 500) / 1000 }
        DurationValidationPolicy.requireValid(expected,
            (measured.videoUs + 500) / 1000,
            if (task.mode == ExportMode.MONTAGE) audioMs ?: 0 else null,
            task.clips.size, task.trashSources)
        diagnostic("VALIDATED expectedMs=$expected videoMs=${(measured.videoUs + 500) / 1000} audioMs=$audioMs")
    }

    private fun publish(file: File, task: ExportRequest) {
        checkCancelled()
        val label = when (task.mode) {
            ExportMode.TRANSCODE -> "转码"
            ExportMode.CUT -> "截取"
            ExportMode.MONTAGE -> "混剪"
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "轻影_${label}_${stamp}_${UUID.randomUUID().toString().take(4)}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Qingying")
            put(MediaStore.Video.Media.IS_PENDING, 1)
            put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
        }
        val uri = requireNotNull(contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)) {
            "无法在相册中创建成片，请检查存储空间。"
        }
        pendingUri = uri
        contentResolver.openOutputStream(uri, "w").use { destination ->
            requireNotNull(destination) { "无法写入相册。" }
            file.inputStream().use { source ->
                val buffer = ByteArray(1024 * 1024)
                var written = 0L
                while (true) {
                    checkCancelled()
                    val count = source.read(buffer)
                    if (count < 0) break
                    destination.write(buffer, 0, count)
                    written += count
                    updateProgress(.96f + .035f * written.toFloat() / file.length(), "正在保存到相册 Movies/Qingying…")
                }
                destination.flush()
            }
        }
        checkCancelled()
        val finished = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
        require(contentResolver.update(uri, finished, null, null) == 1) { "无法完成相册保存，原素材保留。" }
        // Commit: a later cancellation must not remove the visible successful result.
        publishedUri = uri
        pendingUri = null
        diagnostic("PUBLISHED $uri")
    }

    private suspend fun completedState(task: ExportRequest, output: Uri, preserveSources: Boolean = false): ExportState {
        val sources = when (task.mode) {
            ExportMode.MONTAGE -> task.clips.map { it.asset.uri }
            else -> emptyList()
        }.distinct()
        val eligible = if (task.trashSources && !preserveSources && !cancelSignal.get()) {
            withContext(Dispatchers.IO) {
                sources.filter { uri -> sourceSignatures[uri]?.let { it == sourceSignature(uri) } == true }
            }
        } else emptyList()
        val note = buildString {
            append("已保存到相册 Movies/Qingying。")
            if (timingNote.isNotBlank()) append(timingNote)
            if (compatibilityNote.isNotBlank()) append(compatibilityNote)
            if (task.mode == ExportMode.CUT && !task.preciseCut) append("快速截取按关键帧定位，起点可能略有提前。")
            if (task.trashSources && !preserveSources) {
                if (eligible.isNotEmpty()) append("原素材回收需在接下来的系统窗口确认。")
                if (eligible.size < sources.size) append("元数据无法确认或导出期间已变化的原素材已保留。")
            }
        }
        return ExportState(progress = 1f, message = note,
            outputUri = output.toString(), sourceUrisToTrash = eligible)
    }

    private fun requireVideo(source: MediaAsset?): MediaAsset {
        require(source != null && source.kind == MediaKind.VIDEO) { "请先选择一个视频。" }
        return source
    }

    private data class SourceSignature(val size: Long, val modified: Long, val generation: Long)

    private fun sourceSignature(source: String): SourceSignature? = runCatching {
        val uri = Uri.parse(source)
        if (uri.scheme != "content") return@runCatching null
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            fun number(name: String): Long {
                val index = cursor.getColumnIndex(name)
                return if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index) else -1
            }
            val size = number("_size")
            val modified = number("date_modified").takeIf { it >= 0 } ?: number("last_modified")
            val generation = number("generation_modified")
            if (size < 0 || (modified < 0 && generation < 0)) null
            else SourceSignature(size, modified, generation)
        }
    }.getOrNull()

    private fun checkCancelled() {
        if (cancelSignal.get() || !scope.isActive) throw CancellationException("任务已取消，原素材保留。")
    }

    private fun updateProgress(progress: Float, message: String) {
        // Stream-copy may process hundreds of thousands of packets per second.
        // Do not turn each packet into a notification Binder call or UI redraw.
        synchronized(progressLock) {
            val now = SystemClock.elapsedRealtime()
            if (message == lastProgressMessage && now - lastProgressAt < 200) return
            lastProgressMessage = message
            lastProgressAt = now
        }
        ExportController.progress(progress, listOf(message, timingNote, compatibilityNote).filter { it.isNotBlank() }.joinToString(" "))
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID,
            notification(message, (progress * 100).toInt()))
    }

    private fun notification(message: String, progress: Int): Notification {
        val cancel = PendingIntent.getService(this, 1,
            Intent(this, ExportService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 2, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_upload)
            .setContentTitle("轻影 · 媒体处理")
            .setContentText(message)
            .setProgress(100, progress.coerceIn(0, 100), progress == 0)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消", cancel)
            .setOnlyAlertOnce(true).setOngoing(true).build()
    }

    private fun friendlyError(error: Exception): String {
        val message = error.localizedMessage ?: error.javaClass.simpleName
        val cause = error.cause?.localizedMessage?.takeIf { it.isNotBlank() && !message.contains(it) }
        val detail = if (cause == null) message else "$message（$cause）"
        return if (error is ExportException) "设备无法处理此格式或编码设置：$detail。可尝试降低清晰度或使用 SDR 素材。"
        else detail
    }

    private fun diagnostic(message: String) {
        Log.i(TAG, message)
        synchronized(diagnostics) {
            if (diagnostics.length < 256 * 1024) diagnostics.append(message).append('\n')
        }
    }

    private fun finishService() { runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }; stopSelf() }

    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelSignal.set(true)
        job?.cancel(CancellationException("系统限制了后台处理时间，原素材保留。"))
        transformer?.cancel()
        finishService()
    }

    override fun onDestroy() {
        handler.removeCallbacks(progressPoll)
        runCatching { transformer?.cancel() }
        val final = terminalState ?: ExportState(message = "处理服务已停止，原素材保留。")
        val cancelledAfterPublish = cancelSignal.get() && final.outputUri != null
        cancelSignal.set(true)
        scope.cancel()
        // Release busy only after cleanup and stopSelf completed. A new start
        // can no longer be swallowed by this service's previous active job.
        if (request != null && ExportController.cancelled === cancelSignal) {
            ExportController.update(if (cancelledAfterPublish) final.copy(
                sourceUrisToTrash = emptyList(), message = "成片已保存，原素材保留。") else final)
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.qingying.media.EXPORT"
        const val ACTION_CANCEL = "com.qingying.media.CANCEL_EXPORT"
        private const val CHANNEL_ID = "qingying_exports"
        private const val NOTIFICATION_ID = 1701
        private const val TAG = "QingyingExport"
        // Limit large-photo decoding while retaining enough detail for a 4K canvas.
        private const val MAX_PHOTO_DECODE_DIMENSION = 4096
    }
}
