package com.qingying.media.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import com.qingying.media.model.MediaAsset
import com.qingying.media.model.MediaKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private object Thumbnails {
    val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    fun load(context: Context, asset: MediaAsset, large: Boolean): Bitmap? {
        val key = "${asset.uri}:${asset.dateModifiedMs}:$large"
        cache.get(key)?.let { return it }
        val size = if (large) Size(1200, 1000) else Size(256, 256)
        val uri = Uri.parse(asset.uri)
        val image = runCatching { context.contentResolver.loadThumbnail(uri, size, null) }.getOrNull()
            ?: if (asset.kind == MediaKind.IMAGE) runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                var sample = 1
                while (bounds.outWidth / sample > size.width * 2 || bounds.outHeight / sample > size.height * 2) sample *= 2
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                }
            }.getOrNull() else null
        image?.let { cache.put(key, it) }
        return image
    }
}

@Composable
fun MediaThumbnail(asset: MediaAsset, modifier: Modifier = Modifier, large: Boolean = false, fit: Boolean = false) {
    val context = LocalContext.current.applicationContext
    val bitmap by produceState<Bitmap?>(null, asset.uri, asset.dateModifiedMs, large) {
        value = withContext(Dispatchers.IO) { Thumbnails.load(context, asset, large) }
    }
    Box(modifier.background(Color(0xFF141B29)), contentAlignment = Alignment.Center) {
        if (bitmap != null) Image(bitmap!!.asImageBitmap(), asset.name,
            Modifier.fillMaxSize(), contentScale = if (fit) ContentScale.Fit else ContentScale.Crop)
        else Text(if (asset.kind == MediaKind.IMAGE) "▧" else "▶", color = Color(0xFF95A7C8))
    }
}
