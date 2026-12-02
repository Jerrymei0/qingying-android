package com.qingying.media.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.AtomicFile
import com.qingying.media.model.MediaKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.coroutineContext

data class RecoveryEntry(
    val id: String,
    val batchId: String,
    val originalUri: String,
    val name: String,
    val mimeType: String,
    val kind: MediaKind,
    val sizeBytes: Long,
    val sha256: String,
    val savedAtMs: Long,
    val dateTakenMs: Long = 0,
    val dateModifiedMs: Long = 0,
    val dateAddedMs: Long = 0,
    val relativePath: String? = null,
    val restoreUri: String? = null,
)

data class RecoveryBatch(val id: String, val createdAtMs: Long, val entries: List<RecoveryEntry>)

data class RecoveryRestoreResult(val entry: RecoveryEntry, val uri: String, val alreadyPresent: Boolean)

/**
 * Independent, verified copies made BEFORE asking the system to recycle source media.
 * No method in this class deletes or overwrites an original URI. Backups have no expiry.
 * The directory is intentionally in filesDir, so Android app uninstall / clear-data removes it.
 */
class RecoveryBin internal constructor(
    private val directory: File,
    private val access: RecoveryMediaAccess,
    private val now: () -> Long,
) {
    constructor(context: Context) : this(
        File(context.applicationContext.filesDir, "recovery-bin"),
        AndroidRecoveryMediaAccess(context.applicationContext),
        System::currentTimeMillis,
    )

    /** All or nothing: a caller MUST NOT request source removal unless this returns normally. */
    suspend fun prepare(sourceUris: List<String>): RecoveryBatch = withContext(Dispatchers.IO) {
        storageLock.withLock {
            ensureDirectory()
            val batchId = UUID.randomUUID().toString()
            val createdAt = now()
            val createdFiles = mutableListOf<File>()
            try {
                val entries = sourceUris.distinct().map { sourceUri ->
                    coroutineContext.ensureActive()
                    val details = access.inspect(sourceUri)
                    if (details.isTrashed != false || details.isPending != false) {
                        throw IOException("无法确认素材处于正常图库中，保留原素材：${details.name}")
                    }
                    val id = UUID.randomUUID().toString()
                    val partial = File(directory, "$id.partial").also { createdFiles += it }
                    val copied = access.openRead(sourceUri).use { input ->
                        FileOutputStream(partial).use { output -> copyAndDigest(input, output) }
                    }
                    if (copied.size <= 0 || (details.sizeBytes > 0 && details.sizeBytes != copied.size)) {
                        throw IOException("素材备份长度不符：${details.name}")
                    }
                    verifyFile(partial, copied.size, copied.hash)
                    val after = access.inspect(sourceUri)
                    if ((after.sizeBytes > 0 && after.sizeBytes != copied.size) ||
                        details.dateModifiedMs != after.dateModifiedMs ||
                        details.generation != after.generation || after.isTrashed != false || after.isPending != false) {
                        throw IOException("备份期间素材发生变化，保留原素材：${details.name}")
                    }
                    val finalFile = backupFile(id).also { createdFiles += it }
                    if (!partial.renameTo(finalFile)) throw IOException("无法保存素材备份：${details.name}")
                    RecoveryEntry(
                        id, batchId, sourceUri, details.name, details.mimeType, details.kind,
                        copied.size, copied.hash, createdAt, details.dateTakenMs,
                        details.dateModifiedMs, details.dateAddedMs, details.relativePath,
                    )
                }
                val batch = RecoveryBatch(batchId, createdAt, entries)
                writeBatch(batch)
                batch
            } catch (error: Throwable) {
                // Original media has not been touched. Roll back only this unpublished batch.
                createdFiles.forEach { it.delete() }
                AtomicFile(manifestFile(batchId)).delete()
                throw error
            }
        }
    }

    /** Invalid manifests are reported, never silently treated as an empty recycle bin. */
    suspend fun listEntries(): List<RecoveryEntry> = withContext(Dispatchers.IO) {
        storageLock.withLock { readBatches().flatMap { it.entries }.sortedByDescending { it.savedAtMs } }
    }

    /**
     * Restores into a NEW pending MediaStore item, checks its bytes, then publishes it.
     * Existing visible, identical originals are left untouched and reported as already present.
     * A failed or cancelled restore retains its backup. Only our own pending output is removed.
     */
    suspend fun restore(entryId: String): RecoveryRestoreResult = withContext(Dispatchers.IO) {
        storageLock.withLock {
            val entry = findEntry(entryId)
            val backup = backupFile(entry.id)
            verifyFile(backup, entry.sizeBytes, entry.sha256)
            if (originalAlreadyPresent(entry)) {
                removeEntryRecord(entry)
                return@withLock RecoveryRestoreResult(entry, entry.originalUri, true)
            }
            coroutineContext.ensureActive()
            // Persist the destination before publishing. A restart can resume the same item.
            val recordedTarget = entry.restoreUri
            if (recordedTarget != null) {
                val previous = try { access.inspect(recordedTarget) } catch (_: RecoveryItemMissingException) { null }
                if (previous != null) {
                    if (previous.isTrashed != false || previous.isPending == null) {
                        throw IOException("无法确认上次恢复文件的状态，回收站备份已保留")
                    }
                    if (previous.isPending) {
                        // An interrupted write is safe to replace: this is our own pending item.
                        val copied = backup.inputStream().use { input ->
                            access.openWrite(recordedTarget).use { output -> copyAndDigest(input, output) }
                        }
                        requireDigest(copied, entry.sizeBytes, entry.sha256)
                    }
                    val stored = access.openRead(recordedTarget).use { digest(it) }
                    requireDigest(stored, entry.sizeBytes, entry.sha256)
                    if (previous.isPending) access.publishPending(recordedTarget)
                    val visible = access.openRead(recordedTarget).use { digest(it) }
                    requireDigest(visible, entry.sizeBytes, entry.sha256)
                    removeEntryRecord(entry)
                    return@withLock RecoveryRestoreResult(entry, recordedTarget, false)
                }
            }
            coroutineContext.ensureActive()
            val outputUri = access.createPending(entry)
            if (outputUri == entry.originalUri) throw IOException("系统没有为恢复副本创建新文件，备份已保留")
            var published = false
            try {
                replaceEntry(entry.copy(restoreUri = outputUri))
                val copied = backup.inputStream().use { input ->
                    access.openWrite(outputUri).use { output -> copyAndDigest(input, output) }
                }
                requireDigest(copied, entry.sizeBytes, entry.sha256)
                val written = access.openRead(outputUri).use { digest(it) }
                requireDigest(written, entry.sizeBytes, entry.sha256)
                coroutineContext.ensureActive()
                access.publishPending(outputUri)
                published = true
                // Reopen the published item before removing the only guaranteed recovery copy.
                val visible = access.openRead(outputUri).use { digest(it) }
                requireDigest(visible, entry.sizeBytes, entry.sha256)
                removeEntryRecord(entry)
                RecoveryRestoreResult(entry, outputUri, false)
            } catch (error: Throwable) {
                if (!published) runCatching { access.deletePending(outputUri) }
                throw error
            }
        }
    }

    /** Call only following explicit confirmation to permanently remove these app-owned backups. */
    suspend fun deleteEntries(entryIds: Set<String>) = withContext(Dispatchers.IO) {
        storageLock.withLock {
            readBatches().forEach { batch ->
                val removed = batch.entries.filter { it.id in entryIds }
                if (removed.isNotEmpty()) {
                    // Persist remaining records first. Interrupted deletion can leave only harmless extra bytes.
                    writeBatch(batch.copy(entries = batch.entries.filterNot { it.id in entryIds }))
                    removed.forEach { backupFile(it.id).delete() }
                }
            }
        }
    }

    private suspend fun originalAlreadyPresent(entry: RecoveryEntry): Boolean {
        val details = try {
            access.inspect(entry.originalUri)
        } catch (_: RecoveryItemMissingException) {
            return false
        }
        if (details.isTrashed == true) return false
        if (details.isTrashed != false || details.isPending != false) {
            throw IOException("无法确认原素材是否已经恢复，回收站备份已保留")
        }
        // A known different original is preserved; restoration may create a separate verified copy.
        if (details.sizeBytes > 0 && details.sizeBytes != entry.sizeBytes) return false
        return access.openRead(entry.originalUri).use { digest(it) }.let {
            it.size == entry.sizeBytes && it.hash == entry.sha256
        }
    }

    private fun findEntry(id: String): RecoveryEntry = readBatches().flatMap { it.entries }
        .firstOrNull { it.id == id } ?: throw IOException("回收站中没有这份素材")

    private fun removeEntryRecord(entry: RecoveryEntry) {
        val batch = readBatch(manifestFile(entry.batchId))
        writeBatch(batch.copy(entries = batch.entries.filterNot { it.id == entry.id }))
        backupFile(entry.id).delete()
    }

    private fun replaceEntry(entry: RecoveryEntry) {
        val batch = readBatch(manifestFile(entry.batchId))
        writeBatch(batch.copy(entries = batch.entries.map { if (it.id == entry.id) entry else it }))
    }

    private fun ensureDirectory() {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建应用回收站")
    }

    private fun backupFile(id: String): File {
        requireSafeId(id)
        return File(directory, "$id.bin")
    }

    private fun manifestFile(id: String): File {
        requireSafeId(id)
        return File(directory, "$id.json")
    }

    private fun readBatches(): List<RecoveryBatch> {
        if (!directory.exists()) return emptyList()
        // AtomicFile's .bak is recoverable after interruption; include its base once.
        val files = directory.listFiles() ?: throw IOException("无法读取应用回收站")
        val manifestNames = files.mapNotNull {
            when {
                it.name.endsWith(".json") -> it.name
                it.name.endsWith(".json.bak") -> it.name.removeSuffix(".bak")
                else -> null
            }
        }.distinct()
        return manifestNames.map { readBatch(File(directory, it)) }
    }

    private fun readBatch(file: File): RecoveryBatch {
        try {
            val json = AtomicFile(file).openRead().use { JSONObject(it.readBytes().toString(Charsets.UTF_8)) }
            check(json.getInt("version") == 1)
            val id = json.getString("id").also(::requireSafeId)
            check(file.name == "$id.json")
            val entries = json.getJSONArray("entries")
            return RecoveryBatch(id, json.getLong("createdAtMs"), (0 until entries.length()).map { index ->
                val item = entries.getJSONObject(index)
                val entryId = item.getString("id").also(::requireSafeId)
                RecoveryEntry(
                    entryId, id, item.getString("originalUri"), item.getString("name"),
                    item.getString("mimeType"), MediaKind.valueOf(item.getString("kind")),
                    item.getLong("sizeBytes").also { check(it > 0) },
                    item.getString("sha256").also { check(it.matches(Regex("[a-f0-9]{64}"))) },
                    item.getLong("savedAtMs"), item.optLong("dateTakenMs"),
                    item.optLong("dateModifiedMs"), item.optLong("dateAddedMs"),
                    item.optString("relativePath").takeIf { it.isNotBlank() },
                    item.optString("restoreUri").takeIf { it.isNotBlank() },
                )
            })
        } catch (error: Exception) {
            throw IOException("应用回收站清单损坏，已保留备份文件；请勿清除应用数据", error)
        }
    }

    private fun writeBatch(batch: RecoveryBatch) {
        val file = AtomicFile(manifestFile(batch.id))
        if (batch.entries.isEmpty()) {
            file.delete()
            return
        }
        val json = JSONObject().put("version", 1).put("id", batch.id).put("createdAtMs", batch.createdAtMs)
            .put("entries", JSONArray().apply {
                batch.entries.forEach { entry -> put(JSONObject()
                    .put("id", entry.id).put("originalUri", entry.originalUri).put("name", entry.name)
                    .put("mimeType", entry.mimeType).put("kind", entry.kind.name)
                    .put("sizeBytes", entry.sizeBytes).put("sha256", entry.sha256).put("savedAtMs", entry.savedAtMs)
                    .put("dateTakenMs", entry.dateTakenMs).put("dateModifiedMs", entry.dateModifiedMs)
                    .put("dateAddedMs", entry.dateAddedMs).put("relativePath", entry.relativePath.orEmpty())
                    .put("restoreUri", entry.restoreUri.orEmpty())) }
            })
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        val output = file.startWrite()
        try {
            output.write(bytes)
            output.fd.sync()
            file.finishWrite(output)
            // AtomicFile only logs a failed rename. Verify the durable result before relying on it.
            // Java's renameTo cannot replace an existing target on some host filesystems.
            if (!file.baseFile.isFile || !file.baseFile.readBytes().contentEquals(bytes)) {
                val pending = File(file.baseFile.path + ".new")
                if (!pending.isFile || !pending.readBytes().contentEquals(bytes)) {
                    throw IOException("回收站清单保存未完成，备份已保留")
                }
                Files.move(pending.toPath(), file.baseFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                if (!file.baseFile.readBytes().contentEquals(bytes)) {
                    throw IOException("回收站清单校验失败，备份已保留")
                }
            }
        } catch (error: Throwable) {
            file.failWrite(output)
            throw error
        }
    }

    private suspend fun verifyFile(file: File, size: Long, hash: String) {
        if (!file.isFile || file.length() != size) throw IOException("回收站备份不完整，已保留原有数据")
        file.inputStream().use { requireDigest(digest(it), size, hash) }
    }

    private suspend fun copyAndDigest(input: InputStream, output: OutputStream?): DigestResult {
        val sha = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(256 * 1024)
        var count = 0L
        while (true) {
            coroutineContext.ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            output?.write(buffer, 0, read)
            sha.update(buffer, 0, read)
            count += read
        }
        output?.flush()
        if (output is FileOutputStream) output.fd.sync()
        return DigestResult(count, sha.digest().joinToString("") { "%02x".format(it) })
    }

    private suspend fun digest(input: InputStream): DigestResult = copyAndDigest(input, null)

    private fun requireDigest(actual: DigestResult, size: Long, hash: String) {
        if (actual.size != size || actual.hash != hash) throw IOException("素材完整性校验失败，回收站备份已保留")
    }

    private data class DigestResult(val size: Long, val hash: String)

    private companion object {
        val storageLock = Mutex()
        fun requireSafeId(id: String) {
            require(id.matches(Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")))
        }
    }
}

internal data class RecoverySourceDetails(
    val name: String,
    val mimeType: String,
    val kind: MediaKind,
    val sizeBytes: Long,
    val dateTakenMs: Long = 0,
    val dateModifiedMs: Long = 0,
    val dateAddedMs: Long = 0,
    val relativePath: String? = null,
    val isTrashed: Boolean? = null,
    val generation: Long = 0,
    val isPending: Boolean? = null,
)

internal interface RecoveryMediaAccess {
    fun inspect(uri: String): RecoverySourceDetails
    fun openRead(uri: String): InputStream
    fun createPending(entry: RecoveryEntry): String
    fun openWrite(uri: String): OutputStream
    fun publishPending(uri: String)
    fun deletePending(uri: String)
}

internal class RecoveryItemMissingException : IOException("素材记录已不存在")

private class AndroidRecoveryMediaAccess(context: Context) : RecoveryMediaAccess {
    private val context = context.applicationContext
    private val resolver = context.contentResolver

    override fun inspect(uri: String): RecoverySourceDetails {
        val parsed = Uri.parse(uri)
        val query = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        return resolver.query(parsed, null, query, null)?.use { cursor ->
            if (!cursor.moveToFirst()) throw RecoveryItemMissingException()
            val mime = cursor.text(MediaStore.MediaColumns.MIME_TYPE).ifBlank { resolver.getType(parsed).orEmpty() }
            val kind = when {
                mime.startsWith("image/") -> MediaKind.IMAGE
                mime.startsWith("video/") -> MediaKind.VIDEO
                mime.startsWith("audio/") -> MediaKind.AUDIO
                else -> throw IOException("无法识别素材类型，保留原素材")
            }
            RecoverySourceDetails(
                cursor.text(OpenableColumns.DISPLAY_NAME).ifBlank { "恢复素材" }, mime, kind,
                cursor.number(OpenableColumns.SIZE), cursor.number(MediaStore.MediaColumns.DATE_TAKEN),
                cursor.number(MediaStore.MediaColumns.DATE_MODIFIED) * 1000,
                cursor.number(MediaStore.MediaColumns.DATE_ADDED) * 1000,
                cursor.text(MediaStore.MediaColumns.RELATIVE_PATH).takeIf { it.isNotBlank() },
                cursor.getColumnIndex(MediaStore.MediaColumns.IS_TRASHED).takeIf { it >= 0 }
                    ?.let { cursor.getInt(it) == 1 },
                cursor.number(MediaStore.MediaColumns.GENERATION_MODIFIED),
                cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING).takeIf { it >= 0 }
                    ?.let { cursor.getInt(it) == 1 },
            )
        } ?: throw IOException("无法读取素材信息，保留原素材")
    }

    override fun openRead(uri: String): InputStream {
        val parsed = Uri.parse(uri)
        val mediaUri = if (parsed.authority == MediaStore.AUTHORITY) parsed else
            runCatching { MediaStore.getMediaUri(context, parsed) }.getOrNull()
        // Never fall back to a redacted or transcoded stream before removing source media.
        val exact = if (mediaUri != null) MediaStore.setRequireOriginal(mediaUri) else parsed
        val descriptor = resolver.openFileDescriptor(exact, "r")
            ?: throw IOException("无法读取原始素材数据，保留原素材")
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor)
    }

    override fun createPending(entry: RecoveryEntry): String {
        val collection = when (entry.kind) {
            MediaKind.IMAGE -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            MediaKind.VIDEO -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            MediaKind.AUDIO -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val fallbackFolder = when (entry.kind) {
            MediaKind.IMAGE -> "Pictures/QingyingRestored/"
            MediaKind.VIDEO -> "Movies/QingyingRestored/"
            MediaKind.AUDIO -> "Music/QingyingRestored/"
        }
        val allowedTop = when (entry.kind) {
            MediaKind.IMAGE -> setOf("DCIM", "Pictures")
            MediaKind.VIDEO -> setOf("DCIM", "Movies", "Pictures")
            MediaKind.AUDIO -> setOf("Music", "Podcasts", "Ringtones", "Alarms", "Notifications", "Audiobooks")
        }
        val originalFolder = entry.relativePath?.trim('/')?.takeIf {
            it.substringBefore('/') in allowedTop && it.split('/').none { segment -> segment == "." || segment == ".." }
        }?.plus("/")
        val name = entry.name.substringAfterLast('/').substringAfterLast('\\').ifBlank { "恢复素材" }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, entry.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, originalFolder ?: fallbackFolder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (entry.dateTakenMs > 0) put(MediaStore.MediaColumns.DATE_TAKEN, entry.dateTakenMs)
        }
        return resolver.insert(collection, values)?.toString() ?: throw IOException("无法创建恢复文件，备份已保留")
    }

    override fun openWrite(uri: String): OutputStream {
        val descriptor = resolver.openFileDescriptor(Uri.parse(uri), "w")
            ?: throw IOException("无法写入恢复文件，备份已保留")
        return ParcelFileDescriptor.AutoCloseOutputStream(descriptor)
    }

    override fun publishPending(uri: String) {
        val changed = resolver.update(Uri.parse(uri), ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null)
        if (changed != 1) throw IOException("恢复文件发布失败，备份已保留")
    }

    override fun deletePending(uri: String) {
        resolver.delete(Uri.parse(uri), null, null)
    }

    private fun Cursor.text(column: String): String = getColumnIndex(column).takeIf { it >= 0 }
        ?.let { if (isNull(it)) null else getString(it) }.orEmpty()
    private fun Cursor.number(column: String): Long = getColumnIndex(column).takeIf { it >= 0 }
        ?.let { if (isNull(it)) 0 else getLong(it) } ?: 0
}
