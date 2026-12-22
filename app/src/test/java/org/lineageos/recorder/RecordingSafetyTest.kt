/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.ContentUris
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.lineageos.recorder.models.Marker
import org.lineageos.recorder.models.MarkerType
import org.lineageos.recorder.repository.*
import org.lineageos.recorder.utils.PreferencesManager
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RecordingSafetyTest {
    private lateinit var app: Application
    private lateinit var media: TestMedia
    private lateinit var documents: RecordingDirectoryTest.TestDocuments
    private val tree = DocumentsContract.buildTreeDocumentUri("recorder.test.documents", "chosen")
    private val marks = listOf(Marker(1000, MarkerType.IMPORTANT))

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        for (name in listOf("document_recordings", "recent_recording_copies", "preferences", "recording_results")) {
            app.getSharedPreferences(name, 0).edit().clear().commit()
        }
        File(app.filesDir, "document-operation.json").delete()
        app.getExternalFilesDir(Environment.DIRECTORY_RECORDINGS)?.listFiles()?.forEach { it.delete() }
        documents = RecordingDirectoryTest.TestDocuments(File(app.cacheDir, "documents").apply { mkdirs() })
        documents.attachInfo(app, ProviderInfo().apply {
            authority = "recorder.test.documents"; exported = true; grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"
            writePermission = "android.permission.MANAGE_DOCUMENTS"
        })
        ShadowContentResolver.registerProviderInternal("recorder.test.documents", documents)
        media = TestMedia(File(app.cacheDir, "media").apply { mkdirs() })
        media.attachInfo(app, ProviderInfo().apply { authority = "media" })
        ShadowContentResolver.registerProviderInternal("media", media)
    }
    private fun source(name: String, length: Int = 4) =
        File(app.getExternalFilesDir(Environment.DIRECTORY_RECORDINGS), "$name.m4a").apply {
            writeBytes(ByteArray(length) { (it % 127).toByte() })
        }
    private fun original(file: File) = Uri.parse(DocumentRecordings.save(app, tree, file, "audio/mp4"))

    @Test fun cacheEvictsOldestOnlyAndProtectsOrdinaryMediaStoreOriginals() = runBlocking {
        val normal = RecordingsRepository.addRecordingToContentProvider(app, source("ordinary"), "audio/mp4")!!
        val one = source("one"); val first = RecentRecordingCopies.retain(app, original(one), one, "audio/mp4", 8)!!
        val two = source("two"); val second = RecentRecordingCopies.retain(app, original(two), two, "audio/mp4", 8)!!
        val three = source("three"); val third = RecentRecordingCopies.retain(app, original(three), three, "audio/mp4", 8)!!
        assertFalse(media.exists(first))
        assertTrue(media.exists(second)); assertTrue(media.exists(third)); assertTrue(media.exists(Uri.parse(normal)))
        assertEquals(3, documents.files.size)
        assertEquals(setOf(ContentUris.parseId(second), ContentUris.parseId(third)), RecentRecordingCopies.hiddenMediaIds(app))
    }
    @Test fun oversizedFileDoesNotEvictExistingCopies() {
        val file = source("small"); val copy = RecentRecordingCopies.retain(app, original(file), file, "audio/mp4", 8)!!
        val large = source("large", 9)
        assertNull(RecentRecordingCopies.retain(app, original(large), large, "audio/mp4", 8))
        assertTrue(media.exists(copy)); assertEquals(1, media.files.size)
    }
    @Test fun missingOrTruncatedOriginalPromotesCopyInsteadOfEvictingIt() {
        val one = source("one"); val uri = original(one)
        val copy = RecentRecordingCopies.retain(app, uri, one, "audio/mp4", 4)!!
        documents.files.values.single().writeBytes(byteArrayOf(0))
        assertTrue(RecentRecordingCopies.hiddenMediaIds(app).isEmpty())
        val two = source("two")
        assertNotNull(RecentRecordingCopies.retain(app, original(two), two, "audio/mp4", 4))
        assertTrue(media.exists(copy))
    }
    @Test fun deleteFailurePreventsAddingCopiesBeyondLimit() {
        val one = source("one"); val copy = RecentRecordingCopies.retain(app, original(one), one, "audio/mp4", 4)!!
        media.failDelete = true
        val two = source("two")
        assertNull(RecentRecordingCopies.retain(app, original(two), two, "audio/mp4", 4))
        assertTrue(media.exists(copy)); assertEquals(1, media.files.size)
    }
    @Test fun customFolderFailureFallsBackToProtectedMediaStoreOriginal() = runBlocking {
        PreferencesManager(app).storageTree = tree
        documents.failWrite = true
        val file = source("fallback")
        val uri = RecordingsRepository.addRecordingToContentProvider(app, file, "audio/mp4", marks)!!
        assertTrue(uri.startsWith("content://media/")); assertFalse(file.exists())
        assertTrue(RecentRecordingCopies.hiddenMediaIds(app).isEmpty())
        assertEquals(marks, PreferencesManager(app).getMarkers(uri))
    }
    @Test fun bothDestinationsFailRetainsAudioAndMarkersAndStartupRetriesOnce() = runBlocking {
        PreferencesManager(app).storageTree = tree; documents.failWrite = true; media.failPublish = true
        val file = source("retry")
        assertNull(RecordingsRepository.addRecordingToContentProvider(app, file, "audio/mp4", marks))
        assertTrue(file.exists()); assertEquals(marks, PendingRecordings.entries(app).single().markers)
        assertTrue(media.files.isEmpty())
        media.failPublish = false
        RecordingsRepository.recoverPending(app)
        assertFalse(file.exists()); assertTrue(PendingRecordings.entries(app).isEmpty())
        assertEquals(1, media.files.size)
        val saved = media.uri(media.files.keys.single())
        assertEquals(marks, PreferencesManager(app).getMarkers(saved.toString()))
        RecordingsRepository.recoverPending(app)
        assertEquals(1, media.files.size)
    }
    @Test fun failedIndexCommitAfterRenameIsRecoveredWithMarkers() {
        val old = original(source("rename")); PreferencesManager(app).saveMarkers(old.toString(), marks)
        val context = FailingIndexContext(app)
        assertThrows(Exception::class.java) { DocumentRecordings.rename(context, old, "renamed.m4a") }
        assertTrue(documents.files.values.single().name == "renamed.m4a")
        context.fail = false
        DocumentRecordings.recoverPendingOperation(context)
        val renamed = DocumentRecordings.list(app).single().uri
        assertNotEquals(old, renamed)
        assertEquals(marks, PreferencesManager(app).getMarkers(renamed.toString()))
        assertTrue(PreferencesManager(app).getMarkers(old.toString()).isEmpty())
    }
    @Test fun failedIndexCommitAfterDeletionRecoversWithoutDeletingAnotherFile() {
        val old = original(source("delete"))
        val context = FailingIndexContext(app)
        assertThrows(Exception::class.java) { DocumentRecordings.deleteForever(context, old) }
        assertTrue(documents.files.isEmpty())
        context.fail = false
        DocumentRecordings.recoverPendingOperation(context)
        assertTrue(DocumentRecordings.list(app).isEmpty())
    }
    @Test fun interruptedRenameBeforeReturnedUriWasJournaledCanBeLocatedInTree() {
        val old = original(source("interrupted"))
        File(app.filesDir, "document-operation.json").writeText(JSONObject().put("type", "rename")
            .put("old", old.toString()).put("name", "next.m4a").toString())
        DocumentsContract.renameDocument(app.contentResolver, old, "next.m4a")
        DocumentRecordings.recoverPendingOperation(app)
        assertEquals("next.m4a", DocumentRecordings.list(app).single().title)
    }
    @Test fun resultsAreSessionScopedAndReplayedUntilAcknowledged() {
        RecordingResults.begin(app, "one"); RecordingResults.complete(app, "one", "content://saved/1")
        assertNull(RecordingResults.active(app)); assertEquals("content://saved/1", RecordingResults.read(app, "one")?.uri)
        assertEquals("content://saved/1", RecordingResults.read(app, "one")?.uri)
        RecordingResults.begin(app, "two"); RecordingResults.complete(app, "two", null)
        assertNotNull(RecordingResults.read(app, "two")); assertNull(RecordingResults.read(app, "two")!!.uri)
        RecordingResults.acknowledge(app, "one"); assertNull(RecordingResults.read(app, "one"))
        assertNotNull(RecordingResults.read(app, "two"))
    }
    @Test fun serviceFailureDoesNotDeleteTheOnlyFinalizedAudio() {
        val controller = org.robolectric.Robolectric.buildService(
            org.lineageos.recorder.service.SoundRecorderService::class.java).create()
        val service = controller.get()
        val file = source("service-failure")
        PendingRecordings.remember(file, "audio/mp4", marks)
        service.javaClass.getDeclaredField("recordFile").apply { isAccessible = true }.set(service, file)
        service.javaClass.getDeclaredMethod("handleSaveFailure").apply { isAccessible = true }.invoke(service)
        assertTrue(file.exists())
        assertEquals(marks, PendingRecordings.entries(app).single().markers)
        controller.destroy()
        assertTrue(file.exists())
    }
    @Test fun recoveryCompletesTheOriginalSessionInsteadOfUsingGlobalLastRecording() = runBlocking {
        val file = source("session-retry")
        RecordingResults.begin(app, "external-request")
        PendingRecordings.remember(file, "audio/mp4", marks, "external-request")
        PreferencesManager(app).lastItemUri = Uri.parse("content://unrelated/99")
        RecordingsRepository.recoverPending(app)
        val result = RecordingResults.read(app, "external-request")!!
        assertTrue(result.uri!!.startsWith("content://media/"))
        assertNotEquals(PreferencesManager(app).lastItemUri.toString(), result.uri)
        assertNull(RecordingResults.active(app))
    }
    class FailingIndexContext(base: Context) : ContextWrapper(base) {
        var fail = true
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val real = super.getSharedPreferences(name, mode)
            if (name != "document_recordings") return real
            return object : SharedPreferences by real {
                override fun edit(): SharedPreferences.Editor {
                    val editor = real.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun putString(key: String?, value: String?): SharedPreferences.Editor { editor.putString(key, value); return this }
                        override fun commit() = if (fail) false else editor.commit()
                    }
                }
            }
        }
    }
    class TestMedia(private val directory: File) : ContentProvider() {
        val files = linkedMapOf<Long, File>()
        var next = 1L; var failDelete = false; var failPublish = false
        fun uri(id: Long): Uri = Uri.parse("content://media/external_primary/audio/media/$id")
        fun exists(uri: Uri) = ContentUris.parseId(uri) in files
        override fun onCreate() = true
        override fun getType(uri: Uri) = "audio/mp4"
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            val id = next++; files[id] = File(directory, "$id.m4a").apply { writeBytes(byteArrayOf()) }
            return uri(id)
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(files[ContentUris.parseId(uri)] ?: throw FileNotFoundException(), ParcelFileDescriptor.parseMode(mode))
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int =
            if (failPublish) 0 else if (exists(uri)) 1 else 0
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
            if (failDelete) return 0
            return if (files.remove(ContentUris.parseId(uri))?.delete() == true) 1 else 0
        }
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor =
            MatrixCursor(projection ?: arrayOf("_id")).apply {
                val id = uri.lastPathSegment?.toLongOrNull()
                if (id != null && id in files) addRow(columnNames.map { when (it) { "_size" -> files[id]!!.length(); else -> id } })
            }
    }
}
