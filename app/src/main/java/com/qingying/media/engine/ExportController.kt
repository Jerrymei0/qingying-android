package com.qingying.media.engine

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.qingying.media.model.ExportRequest
import com.qingying.media.model.ExportState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/** Process-scoped state survives Activity recreation; the foreground service owns the work. */
object ExportController {
    private val mutableState = MutableStateFlow(ExportState())
    val state: StateFlow<ExportState> = mutableState.asStateFlow()
    @Volatile internal var cancelled = AtomicBoolean(false)
        private set
    private var pending: ExportRequest? = null

    @Synchronized
    fun start(context: Context, request: ExportRequest) {
        if (mutableState.value.running) return
        // Each run owns its cancellation token. A delayed old service cleanup
        // cannot cancel or reactivate a newly started export.
        cancelled = AtomicBoolean(false)
        pending = request
        mutableState.value = ExportState(running = true, message = "正在准备媒体任务…")
        try {
            ContextCompat.startForegroundService(context.applicationContext,
                Intent(context, ExportService::class.java).setAction(ExportService.ACTION_START))
        } catch (error: Exception) {
            pending = null
            mutableState.value = ExportState(error = "无法启动导出服务：${error.localizedMessage}",
                message = "启动失败，原素材保留。")
        }
    }

    fun cancel(context: Context) {
        if (!mutableState.value.running) return
        cancelled.set(true)
        mutableState.value = mutableState.value.copy(message = "正在取消并清理本次临时文件…")
        runCatching {
            context.applicationContext.startService(
                Intent(context, ExportService::class.java).setAction(ExportService.ACTION_CANCEL))
        }
    }

    @Synchronized
    fun clearResult() {
        if (!mutableState.value.running) mutableState.value = ExportState()
    }

    @Synchronized
    internal fun takeRequest(): ExportRequest? = pending.also { pending = null }

    internal fun update(value: ExportState) { mutableState.value = value }

    internal fun progress(value: Float, message: String) {
        if (mutableState.value.running) mutableState.value = mutableState.value.copy(
            progress = value.coerceIn(0f, .999f), message = message)
    }
}
