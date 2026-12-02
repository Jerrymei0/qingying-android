package com.qingying.media

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.WindowManager
import com.qingying.media.engine.ExportController
import com.qingying.media.model.CanvasBasis
import com.qingying.media.model.ExportMode
import com.qingying.media.model.ExportRequest
import com.qingying.media.model.ExportState
import com.qingying.media.model.FillMode
import com.qingying.media.model.MediaAsset
import com.qingying.media.model.MediaKind
import com.qingying.media.model.TimelineClip
import java.io.File
import java.util.UUID
import kotlin.math.abs

/**
 * Optional, separately installed test-APK runner for the six supplied real media files.
 * No test component is included in the application APK. It only deletes MediaStore
 * copies that it created itself; successfully published movies remain available.
 */
class RealMediaExportInstrumentation : Instrumentation() {
    private var arguments = Bundle()
    private val createdSources = mutableListOf<Uri>()
    private val report = StringBuilder()

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        this.arguments = arguments ?: Bundle()
        start()
    }

    override fun onStart() {
        super.onStart()
        var failure: Throwable? = null
        try {
            val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            runOnMainSync { activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            waitForIdleSync()
            check(!ExportController.state.value.running) { "已有导出任务正在进行，测试未启动。" }
            val sourceDirectory = File(targetContext.filesDir, "test-fixtures")
            val assets = FIXTURES.map { fixture -> createSourceCopy(sourceDirectory, fixture) }
            val clips = assets.map { TimelineClip(asset = it, imageDurationMs = 3000) }
            val selectedCase = (arguments.getString("case", "both") ?: "both").lowercase()
            require(selectedCase in setOf("both", "video", "photo")) { "case 只能为 both、video 或 photo。" }
            val timeoutMs = arguments.getString("timeoutSeconds")?.toLongOrNull()
                ?.coerceIn(20, 600)?.times(1000) ?: 180_000L
            if (selectedCase != "photo") {
                runCase("VIDEO_100", clips, CanvasBasis.VIDEO, 100, 852, 480, timeoutMs)
            }
            if (selectedCase != "video") {
                runCase("PHOTO_50", clips, CanvasBasis.PHOTO, 50, 540, 618, timeoutMs)
            }
            line("PASS: real content:// mixed-media export cases completed; successful movies retained.")
        } catch (error: Throwable) {
            failure = error
            line("FAIL: ${error.javaClass.simpleName}: ${error.message}")
            val stack = Log.getStackTraceString(error)
            report.append(stack).append('\n')
            Log.e(TAG, "Real-media export instrumentation failed", error)
        } finally {
            val stopped = cancelAndWaitIfNeeded()
            if (stopped) {
                // These exact URIs are the complete deletion scope. User originals,
                // published output URIs and the pushed fixture files are never deleted.
                var cleaned = 0
                createdSources.forEach { uri ->
                    runCatching { targetContext.contentResolver.delete(uri, null, null) }
                        .onSuccess { if (it > 0) cleaned++ }
                        .onFailure { line("TEMP_COPY_CLEANUP_FAILED $uri: ${it.message}") }
                }
                line("Temporary MediaStore copies cleaned: $cleaned/${createdSources.size}")
            } else {
                line("Export cancellation has not completed; temporary copies retained: ${createdSources.joinToString()}")
            }
            runCatching {
                File(targetContext.filesDir, "test-results").apply { mkdirs() }
                    .resolve("real-media-export-latest.txt").writeText(report.toString())
            }
        }
        finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString(REPORT_KEY_STREAMRESULT, report.toString())
            putString("result", if (failure == null) "PASS" else "FAIL")
            failure?.let { putString("stack", Log.getStackTraceString(it)) }
        })
    }

    private fun createSourceCopy(directory: File, fixture: Fixture): MediaAsset {
        val source = File(directory, fixture.name)
        require(source.isFile && source.length() > 0) { "缺少测试素材：${source.absolutePath}" }
        val displayName = "Qingying_debug_${UUID.randomUUID().toString().take(8)}_${fixture.name}"
        val collection = if (fixture.kind == MediaKind.IMAGE)
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relativePath = if (fixture.kind == MediaKind.IMAGE)
            "${Environment.DIRECTORY_PICTURES}/QingyingTest" else "${Environment.DIRECTORY_MOVIES}/QingyingTest"
        val mime = if (fixture.kind == MediaKind.IMAGE) "image/jpeg" else "video/mp4"
        val uri = requireNotNull(targetContext.contentResolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        })) { "无法创建测试素材副本：${fixture.name}" }
        createdSources += uri
        requireNotNull(targetContext.contentResolver.openOutputStream(uri, "w")) {
            "无法写入测试素材副本：${fixture.name}"
        }.use { destination -> source.inputStream().use { it.copyTo(destination) } }
        check(targetContext.contentResolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null) == 1) { "无法发布测试素材副本：${fixture.name}" }
        line("SOURCE ${fixture.name}: $uri, bytes=${source.length()}, catalogMs=${fixture.durationMs}")
        val now = System.currentTimeMillis()
        return MediaAsset(uri.toString(), displayName, fixture.kind, fixture.width, fixture.height,
            durationMs = fixture.durationMs, dateModifiedMs = now, dateAddedMs = now,
            mimeType = mime, sizeBytes = source.length(), album = "QingyingTest")
    }

    private fun runCase(
        name: String,
        clips: List<TimelineClip>,
        basis: CanvasBasis,
        scale: Int,
        expectedWidth: Int,
        expectedHeight: Int,
        timeoutMs: Long,
    ) {
        line("START $name: canvas=$expectedWidth x $expectedHeight, expected duration≈99.47s")
        runOnMainSync {
            check(!ExportController.state.value.running) { "上一导出尚未结束。" }
            ExportController.clearResult()
            ExportController.start(targetContext, ExportRequest(
                mode = ExportMode.MONTAGE, clips = clips,
                fillMode = FillMode.BLUR, trashSources = false,
                canvasBasis = basis, canvasScalePercent = scale,
            ))
        }
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var lastStatusAt = 0L
        while (true) {
            val state = ExportController.state.value
            if (!state.running) {
                check(state.error == null) { "$name export error: ${state.error}" }
                check(state.sourceUrisToTrash.isEmpty()) { "$name unexpectedly requested source recycling." }
                val output = requireNotNull(state.outputUri) { "$name did not publish an output: ${state.message}" }
                verifyOutput(name, Uri.parse(output), expectedWidth, expectedHeight)
                // Both cases must continue to have all six unmodified, readable test copies.
                createdSources.forEach { uri ->
                    requireNotNull(targetContext.contentResolver.openAssetFileDescriptor(uri, "r")) {
                        "$name source copy became unreadable: $uri"
                    }.use { }
                }
                line("PASS $name: no recycling requested; six source copies remain readable.")
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastStatusAt >= 5_000) {
                lastStatusAt = now
                progress(name, state)
            }
            check(now < deadline) { "$name timed out after ${timeoutMs / 1000}s; last state: $state" }
            SystemClock.sleep(500)
        }
    }

    private fun verifyOutput(name: String, uri: Uri, expectedWidth: Int, expectedHeight: Int) {
        val metadata = MediaMetadataRetriever()
        val width: Int
        val height: Int
        val duration: Long
        try {
            metadata.setDataSource(targetContext, uri)
            val rawWidth = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val rawHeight = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            width = if (rotation.mod(180) == 90) rawHeight else rawWidth
            height = if (rotation.mod(180) == 90) rawWidth else rawHeight
            duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
        } finally { metadata.release() }
        val bytes = targetContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1
        line("OUTPUT $name: uri=$uri, width=$width, height=$height, durationMs=$duration, bytes=$bytes")
        check(width > 0 && height > 0 && bytes > 1024) { "$name output has invalid dimensions or byte size." }
        check(width == expectedWidth && height == expectedHeight) {
            "$name dimensions $width x $height differ from requested $expectedWidth x $expectedHeight; check encoder fallback."
        }
        check(abs(duration - EXPECTED_DURATION_MS) <= 1000) {
            "$name duration $duration ms differs from expected $EXPECTED_DURATION_MS ms."
        }
    }

    private fun cancelAndWaitIfNeeded(): Boolean {
        if (!ExportController.state.value.running) return true
        runCatching { runOnMainSync { ExportController.cancel(targetContext) } }
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (ExportController.state.value.running && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(250)
        return !ExportController.state.value.running
    }

    private fun progress(name: String, state: ExportState) {
        val message = "$name ${(state.progress * 100).toInt()}% ${state.message}"
        Log.i(TAG, message)
        sendStatus(1, Bundle().apply {
            putString("class", this@RealMediaExportInstrumentation.javaClass.name)
            putString("test", name)
            putString(REPORT_KEY_STREAMRESULT, "$message\n")
        })
    }

    private fun line(message: String) {
        report.append(message).append('\n')
        Log.i(TAG, message)
    }

    private data class Fixture(val name: String, val kind: MediaKind, val width: Int, val height: Int, val durationMs: Long = 0)

    companion object {
        private const val TAG = "QingyingRealMediaTest"
        private const val EXPECTED_DURATION_MS = 99_467L
        private val FIXTURES = listOf(
            Fixture("portrait-1.jpg", MediaKind.IMAGE, 1080, 1234),
            Fixture("portrait-2.jpg", MediaKind.IMAGE, 795, 852),
            Fixture("portrait-3.jpg", MediaKind.IMAGE, 592, 851),
            Fixture("fragmented-index.mp4", MediaKind.VIDEO, 480, 840, 25_533),
            Fixture("landscape-av1.mp4", MediaKind.VIDEO, 852, 480, 30_500),
            Fixture("portrait-av1.mp4", MediaKind.VIDEO, 480, 852, 29_500),
        )
    }
}
