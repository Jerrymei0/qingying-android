package com.qingying.media.data

import com.qingying.media.model.MediaKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class RecoveryBinTest {
    @get:Rule val temporary = TemporaryFolder()
    private val originalUri = "content://media/external_primary/images/media/12"
    private val bytes = ByteArray(1024) { (it % 251).toByte() }

    @Test fun batchSurvivesNewInstanceWithExactBytesAndMetadata() = runBlocking {
        val access = FakeAccess().apply { add(originalUri, bytes) }
        val directory = temporary.newFolder()
        val entry = bin(directory, access).prepare(listOf(originalUri, originalUri)).entries.single()
        assertArrayEquals(bytes, File(directory, "${entry.id}.bin").readBytes())
        assertEquals(sha(bytes), entry.sha256)
        assertEquals(bytes.size.toLong(), entry.sizeBytes)
        assertEquals("DCIM/Camera/", entry.relativePath)
        assertEquals(1234, entry.dateTakenMs)
        assertEquals(listOf(entry), bin(directory, access).listEntries())
        assertTrue(access.deleted.isEmpty())
    }

    @Test fun interruptedSourceReadRollsBackWholeBatchAndNeverTouchesSources() = runBlocking {
        val bad = "$originalUri-bad"
        val access = FakeAccess().apply { add(originalUri, bytes); add(bad, bytes); failRead = bad }
        val directory = temporary.newFolder()
        expectIOException { bin(directory, access).prepare(listOf(originalUri, bad)) }
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        assertTrue(bin(directory, access).listEntries().isEmpty())
        assertEquals(2, access.items.size)
        assertTrue(access.deleted.isEmpty())
    }

    @Test fun incompleteCopyCannotAuthorizeRecycling() = runBlocking {
        val access = FakeAccess().apply {
            add(originalUri, bytes)
            items.getValue(originalUri).details = details().copy(sizeBytes = bytes.size + 1L)
        }
        val directory = temporary.newFolder()
        expectIOException { bin(directory, access).prepare(listOf(originalUri)) }
        assertTrue(bin(directory, access).listEntries().isEmpty())
        assertArrayEquals(bytes, access.items.getValue(originalUri).bytes)
    }

    @Test fun sourceChangedWhileBackingUpCancelsTheWholeBatch() = runBlocking {
        val access = FakeAccess().apply {
            add(originalUri, bytes)
            afterRead = { items.getValue(originalUri).details = details().copy(generation = 8) }
        }
        val directory = temporary.newFolder()
        expectIOException { bin(directory, access).prepare(listOf(originalUri)) }
        assertTrue(bin(directory, access).listEntries().isEmpty())
        assertTrue(access.deleted.isEmpty())
    }

    @Test fun corruptedBackupIsKeptAndNeverPublished() = runBlocking {
        val access = FakeAccess().apply { add(originalUri, bytes) }
        val directory = temporary.newFolder()
        val storage = bin(directory, access)
        val entry = storage.prepare(listOf(originalUri)).entries.single()
        access.items.remove(originalUri)
        File(directory, "${entry.id}.bin").writeBytes(ByteArray(bytes.size))
        expectIOException { storage.restore(entry.id) }
        assertEquals(0, access.created)
        assertEquals(1, storage.listEntries().size)
    }

    @Test fun permissionDeniedWhileCheckingOriginalRetainsBackupWithoutCreatingTarget() = runBlocking {
        val access = FakeAccess().apply { add(originalUri, bytes) }
        val storage = bin(temporary.newFolder(), access)
        val entry = storage.prepare(listOf(originalUri)).entries.single()
        access.denyInspect = originalUri
        try { storage.restore(entry.id); fail("Expected SecurityException") } catch (_: SecurityException) { /* expected */ }
        assertEquals(0, access.created)
        assertEquals(1, storage.listEntries().size)
        assertTrue(access.deleted.isEmpty())
    }

    @Test fun unknownOriginalStateRetainsBackupWithoutCreatingTarget() = runBlocking {
        val access = FakeAccess().apply { add(originalUri, bytes) }
        val storage = bin(temporary.newFolder(), access)
        val entry = storage.prepare(listOf(originalUri)).entries.single()
        access.items.getValue(originalUri).details = details().copy(isTrashed = null)
        expectIOException { storage.restore(entry.id) }
        assertEquals(0, access.created)
        assertEquals(1, storage.listEntries().size)
        assertTrue(access.deleted.isEmpty())
    }

    @Test fun originalReadFailureRetainsBackupWithoutCreatingTarget() = runBlocking {
        val access = FakeAccess().apply { add(originalUri, bytes) }
        val storage = bin(temporary.newFolder(), access)
        val entry = storage.prepare(listOf(originalUri)).entries.single()
        access.failRead = originalUri
        expectIOException { storage.restore(entry.id) }
        assertEquals(0, access.created)
        assertEquals(1, storage.listEntries().size)
    }

    @Test fun identicalVisibleOriginalIsNotDuplicatedOrOverwritten() = runBlocking {
        val access = FakeAccess().apply { add(originalUri, bytes) }
        val directory = temporary.newFolder()
        val storage = bin(directory, access)
        val entry = storage.prepare(listOf(originalUri)).entries.single()
        val result = storage.restore(entry.id)
        assertTrue(result.alreadyPresent)
        assertEquals(originalUri, result.uri)
        assertEquals(0, access.created)
        assertTrue(storage.listEntries().isEmpty())
        assertArrayEquals(bytes, access.items.getValue(originalUri).bytes)
        assertTrue(access.deleted.isEmpty())
    }

    @Test fun changedOriginalIsPreservedAndBackupRestoresToNewItem() = runBlocking {
        val access = FakeAccess().apply { add(originalUri, bytes) }
        val storage = bin(temporary.newFolder(), access)
        val entry = storage.prepare(listOf(originalUri)).entries.single()
        access.items.getValue(originalUri).bytes = ByteArray(bytes.size) { 7 }
        val result = storage.restore(entry.id)
        assertFalse(result.alreadyPresent)
        assertNotEquals(originalUri, result.uri)
        assertArrayEquals(ByteArray(bytes.size) { 7 }, access.items.getValue(originalUri).bytes)
        assertArrayEquals(bytes, access.items.getValue(result.uri).bytes)
        assertFalse(access.items.getValue(result.uri).details.isPending!!)
        assertTrue(storage.listEntries().isEmpty())
        assertTrue(access.deleted.isEmpty())
    }

    @Test fun readableTrashedOriginalIsNotMistakenForAlreadyRestored() = runBlocking {
        val access = FakeAccess().apply { add(originalUri, bytes) }
        val storage = bin(temporary.newFolder(), access)
        val entry = storage.prepare(listOf(originalUri)).entries.single()
        access.items.getValue(originalUri).details = details().copy(isTrashed = true)
        val result = storage.restore(entry.id)
        assertFalse(result.alreadyPresent)
        assertNotEquals(originalUri, result.uri)
        assertTrue(access.items.getValue(originalUri).details.isTrashed!!)
        assertArrayEquals(bytes, access.items.getValue(result.uri).bytes)
    }

    @Test fun failedRestoreKeepsBackupAndDeletesOnlyItsOwnPendingFile() = runBlocking {
        val access = FakeAccess().apply { add(originalUri, bytes) }
        val storage = bin(temporary.newFolder(), access)
        val entry = storage.prepare(listOf(originalUri)).entries.single()
        access.items.remove(originalUri)
        access.failWrite = true
        expectIOException { storage.restore(entry.id) }
        assertEquals(1, storage.listEntries().size)
        assertEquals(listOf("content://media/restored/1"), access.deleted)
        access.failWrite = false
        val restored = storage.restore(entry.id)
        assertArrayEquals(bytes, access.items.getValue(restored.uri).bytes)
    }

    @Test fun interruptedPendingWriteResumesSameDestinationAfterRestart() = runBlocking {
        val access = FakeAccess().apply { add(originalUri, bytes) }
        val directory = temporary.newFolder()
        val entry = bin(directory, access).prepare(listOf(originalUri)).entries.single()
        access.items.remove(originalUri)
        access.failWrite = true
        access.failDelete = true
        expectIOException { bin(directory, access).restore(entry.id) }
        assertEquals("content://media/restored/1", bin(directory, access).listEntries().single().restoreUri)
        access.failWrite = false
        access.failDelete = false
        val restored = bin(directory, access).restore(entry.id)
        assertEquals("content://media/restored/1", restored.uri)
        assertEquals(1, access.created)
        assertArrayEquals(bytes, access.items.getValue(restored.uri).bytes)
    }

    @Test fun interruptionAfterPublicationDoesNotPublishDuplicateOnRetry() = runBlocking {
        val access = FakeAccess().apply { add(originalUri, bytes) }
        val directory = temporary.newFolder()
        val entry = bin(directory, access).prepare(listOf(originalUri)).entries.single()
        access.items.remove(originalUri)
        access.failPublishedReadOnce = true
        expectIOException { bin(directory, access).restore(entry.id) }
        assertEquals(1, bin(directory, access).listEntries().size)
        assertTrue(access.deleted.isEmpty())
        val restored = bin(directory, access).restore(entry.id)
        assertEquals("content://media/restored/1", restored.uri)
        assertEquals(1, access.created)
        assertTrue(bin(directory, access).listEntries().isEmpty())
    }

    @Test fun explicitBackupDeletionDoesNotDeleteOriginalMedia() = runBlocking {
        val access = FakeAccess().apply { add(originalUri, bytes) }
        val directory = temporary.newFolder()
        val storage = bin(directory, access)
        val entry = storage.prepare(listOf(originalUri)).entries.single()
        storage.deleteEntries(setOf(entry.id))
        assertTrue(storage.listEntries().isEmpty())
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        assertArrayEquals(bytes, access.items.getValue(originalUri).bytes)
        assertTrue(access.deleted.isEmpty())
    }

    @Test fun damagedManifestIsReportedWithoutRemovingBackupBytes() = runBlocking {
        val access = FakeAccess().apply { add(originalUri, bytes) }
        val directory = temporary.newFolder()
        val storage = bin(directory, access)
        val entry = storage.prepare(listOf(originalUri)).entries.single()
        File(directory, "${entry.batchId}.json").writeText("broken")
        expectIOException { storage.listEntries() }
        assertTrue(File(directory, "${entry.id}.bin").exists())
    }

    private fun bin(directory: File, access: FakeAccess) = RecoveryBin(directory, access) { 5000L }

    private fun details() = RecoverySourceDetails(
        "source.jpg", "image/jpeg", MediaKind.IMAGE, bytes.size.toLong(),
        dateTakenMs = 1234, dateModifiedMs = 2345, dateAddedMs = 3456,
        relativePath = "DCIM/Camera/", isTrashed = false, generation = 7, isPending = false,
    )

    private suspend fun expectIOException(action: suspend () -> Any?) {
        try { action(); fail("Expected IOException") } catch (_: IOException) { /* expected */ }
    }

    private fun sha(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
        .joinToString("") { "%02x".format(it) }

    private inner class FakeAccess : RecoveryMediaAccess {
        val items = linkedMapOf<String, Item>()
        val deleted = mutableListOf<String>()
        var created = 0
        var failRead: String? = null
        var denyInspect: String? = null
        var failWrite = false
        var failDelete = false
        var failPublishedReadOnce = false
        var afterRead: (() -> Unit)? = null

        fun add(uri: String, data: ByteArray) { items[uri] = Item(data.copyOf(), details()) }
        override fun inspect(uri: String): RecoverySourceDetails {
            if (denyInspect == uri) throw SecurityException("Permission denied")
            return items[uri]?.details ?: throw RecoveryItemMissingException()
        }

        override fun openRead(uri: String): InputStream {
            val item = items[uri] ?: throw IOException("Missing item")
            if (failPublishedReadOnce && uri.startsWith("content://media/restored/") && item.details.isPending == false) {
                failPublishedReadOnce = false
                throw IOException("Process interrupted after publish")
            }
            if (failRead == uri) return object : InputStream() {
                var read = false
                override fun read(): Int { if (read) throw IOException("Interrupted read"); read = true; return 1 }
            }
            return object : ByteArrayInputStream(item.bytes) {
                override fun close() { super.close(); afterRead?.also { afterRead = null; it() } }
            }
        }

        override fun createPending(entry: RecoveryEntry): String {
            val uri = "content://media/restored/${++created}"
            items[uri] = Item(byteArrayOf(), details().copy(sizeBytes = 0, isPending = true))
            return uri
        }

        override fun openWrite(uri: String): OutputStream {
            assertTrue("Only a new pending item may be written", items.getValue(uri).details.isPending == true)
            return object : ByteArrayOutputStream() {
                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                    if (failWrite) { super.write(buffer, offset, length / 2); throw IOException("No space") }
                    super.write(buffer, offset, length)
                }
                override fun close() {
                    super.close()
                    items.getValue(uri).also { item ->
                        item.bytes = toByteArray()
                        item.details = item.details.copy(sizeBytes = item.bytes.size.toLong())
                    }
                }
            }
        }

        override fun publishPending(uri: String) {
            items.getValue(uri).also { it.details = it.details.copy(isPending = false) }
        }

        override fun deletePending(uri: String) {
            assertTrue("Original media must never be deleted", uri.startsWith("content://media/restored/"))
            if (failDelete) throw IOException("Process interrupted before pending cleanup")
            deleted += uri
            items.remove(uri)
        }
    }

    private data class Item(var bytes: ByteArray, var details: RecoverySourceDetails)
}
