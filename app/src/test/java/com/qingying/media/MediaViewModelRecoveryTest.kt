package com.qingying.media

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.qingying.media.engine.ExportController
import com.qingying.media.model.ExportState
import com.qingying.media.model.MediaAsset
import com.qingying.media.model.MediaKind
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Guards around the permission prompt must hold before any source-removal request is prepared. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MediaViewModelRecoveryTest {
    private lateinit var store: ViewModelStore
    private lateinit var model: MediaViewModel
    private val completion = ExportState(progress = 1f,
        outputUri = "content://media/external_primary/video/media/100",
        sourceUrisToTrash = listOf("content://media/external_primary/images/media/8"))

    @Before fun createModelWithSuccessfulExport() {
        val application = RuntimeEnvironment.getApplication()
        application.getSharedPreferences("gallery", Context.MODE_PRIVATE).edit().clear().commit()
        ExportController.takeRequest()
        ExportController.update(completion)
        store = ViewModelStore()
        val provider = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(application))
        model = provider[MediaViewModel::class.java]
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(completion, model.state.value.export)
    }

    @After fun releaseModelAndSharedExportState() {
        store.clear()
        ExportController.takeRequest()
        ExportController.update(ExportState())
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun claimingCompletedExportImmediatelyLocksRecoveryBeforePermissionReturns() {
        assertFalse(model.state.value.recoveryBusy)
        assertTrue(model.claimTrashRequest())
        assertTrue(model.state.value.recoveryBusy)
        assertNull(model.recoverySystemRequest.value)
    }

    @Test fun deniedOriginalMediaPermissionUnlocksWithoutPreparingASystemRequest() {
        assertTrue(model.claimTrashRequest())
        model.onOriginalMediaPermissionDenied()
        // Even a delayed preparation callback must not resurrect the denied batch.
        model.prepareTrashRequest()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(model.state.value.recoveryBusy)
        assertNull(model.recoverySystemRequest.value)
        assertEquals(completion, ExportController.state.value)
        assertTrue(model.state.value.recoveryMessage.orEmpty().contains("未请求移动原素材"))
    }

    @Test fun theSameCompletedOutputCannotBeClaimedTwiceEvenAfterPermissionDenial() {
        assertTrue(model.claimTrashRequest())
        assertFalse(model.claimTrashRequest())
        model.onOriginalMediaPermissionDenied()
        assertFalse(model.claimTrashRequest())
        assertNull(model.recoverySystemRequest.value)
    }

    @Test fun startingAnotherExportIsBlockedWhileOriginalPermissionIsPending() {
        model.selectAsset(MediaAsset("content://media/external_primary/video/media/7",
            "source.mp4", MediaKind.VIDEO, width = 1920, height = 1080, durationMs = 30_000))
        assertTrue(model.claimTrashRequest())
        model.exportTranscode(480)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(completion, ExportController.state.value)
        assertNull(ExportController.takeRequest())
        assertTrue(model.state.value.recoveryBusy)
        assertNull(model.recoverySystemRequest.value)
        assertTrue(model.state.value.notice.orEmpty().contains("请等待原素材保护或还原完成"))
    }
}
