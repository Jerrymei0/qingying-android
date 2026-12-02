package com.qingying.media

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.qingying.media.ui.QingyingApp
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model: MediaViewModel by lazy { ViewModelProvider(this)[MediaViewModel::class.java] }
    private var pendingExport: (() -> Unit)? = null
    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshPermissionState()
    }
    private val notificationLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        pendingExport?.invoke()
        pendingExport = null
    }
    private val filesLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris.forEach { uri ->
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        model.importUris(uris)
    }
    private val trashLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        model.onTrashResult(it.resultCode == Activity.RESULT_OK)
    }
    private val originalMediaPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) model.prepareTrashRequest() else model.onOriginalMediaPermissionDenied()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.recoverySystemRequest.collect { pending ->
                    if (pending != null) {
                        model.consumeRecoverySystemRequest(pending)
                        runCatching { trashLauncher.launch(IntentSenderRequest.Builder(pending.intentSender).build()) }
                            .onFailure { model.onRecoveryLaunchFailed(it.message) }
                    }
                }
            }
        }
        setContent {
            QingyingApp(
                model = model,
                requestMediaPermission = ::requestMediaPermission,
                importFiles = { filesLauncher.launch(arrayOf("image/*", "video/*", "application/octet-stream", "application/mp4")) },
                refreshGallery = ::refreshPermissionState,
                runExport = ::runWithNotificationPermission,
                requestTrash = {
                    if (model.claimTrashRequest()) {
                        if (granted(Manifest.permission.ACCESS_MEDIA_LOCATION)) model.prepareTrashRequest()
                        else runCatching { originalMediaPermissionLauncher.launch(Manifest.permission.ACCESS_MEDIA_LOCATION) }
                            .onFailure { model.onRecoveryLaunchFailed(it.message) }
                    }
                },
                openOutput = { openOutput(it, share = false) },
                shareOutput = { openOutput(it, share = true) },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionState()
    }

    private fun granted(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun refreshPermissionState() {
        if (Build.VERSION.SDK_INT >= 33) {
            val image = granted(Manifest.permission.READ_MEDIA_IMAGES)
            val video = granted(Manifest.permission.READ_MEDIA_VIDEO)
            val selected = Build.VERSION.SDK_INT >= 34 && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            model.refreshGallery(image || video || selected, (image || video || selected) && !(image && video))
        } else {
            model.refreshGallery(granted(Manifest.permission.READ_EXTERNAL_STORAGE))
        }
    }

    private fun requestMediaPermission() {
        val permissions = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        permissionLauncher.launch(permissions)
    }

    private fun runWithNotificationPermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            pendingExport = action
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else action()
    }

    private fun openOutput(uri: String, share: Boolean) {
        val output = Uri.parse(uri)
        val intent = if (share) Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, output)
            clipData = ClipData.newRawUri("轻影成片", output)
        } else Intent(Intent.ACTION_VIEW).setDataAndType(output, "video/mp4")
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(if (share) Intent.createChooser(intent, "分享成片") else intent) }
            .onFailure { Toast.makeText(this, "未找到可打开该成片的应用，可从系统相册查看。", Toast.LENGTH_LONG).show() }
    }
}
