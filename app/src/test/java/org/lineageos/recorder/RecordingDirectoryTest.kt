/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder

import android.app.Application
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.provider.OpenableColumns
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.lineageos.recorder.models.Marker
import org.lineageos.recorder.models.MarkerType
import org.lineageos.recorder.repository.DocumentRecordings
import org.lineageos.recorder.repository.RecordingsRepository
import org.lineageos.recorder.utils.PreferencesManager
import org.lineageos.recorder.viewmodels.RecordingsViewModel
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import java.io.File
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RecordingDirectoryTest {
    private lateinit var app: Application
    private lateinit var provider: TestDocuments
    private lateinit var preferences: PreferencesManager
    private val tree = DocumentsContract.buildTreeDocumentUri("recorder.test.documents", "chosen")

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("document_recordings", 0).edit().clear().commit()
        File(app.filesDir, "document-operation.json").delete()
        preferences = PreferencesManager(app)
        provider = TestDocuments(File(app.cacheDir, "provider").apply { mkdirs() })
        provider.attachInfo(app, ProviderInfo().apply {
            authority = "recorder.test.documents"
            exported = true
            grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"
            writePermission = "android.permission.MANAGE_DOCUMENTS"
        })
        ShadowContentResolver.registerProviderInternal("recorder.test.documents", provider)
    }

    private fun audio(): File = File(app.cacheDir, "meeting.m4a").apply {
        writeBytes(byteArrayOf(1, 2, 3, 4))
        ShadowMediaMetadataRetriever.addMetadata(absolutePath,
            MediaMetadataRetriever.METADATA_KEY_DURATION, "4200")
    }

    @Test fun freshSettingsUseRecordingsStereoAnd192kbps() {
        assertNull(preferences.storageTree)
        assertEquals(2, preferences.audioChannels)
        assertEquals(192000, preferences.bitRate)
    }

    @Test fun repositoryWritesDirectlyIntoChosenFolderAndRemovesTemporaryFile() = runBlocking {
        preferences.storageTree = tree
        val source = audio()
        val uri = RecordingsRepository.addRecordingToContentProvider(app, source, "audio/mp4")
        assertNotNull(uri)
        assertEquals("chosen", provider.lastParent)
        assertEquals(1, provider.created)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), provider.files.values.single().readBytes())
        assertFalse(source.exists())
        val recording = DocumentRecordings.list(app).single()
        assertEquals(4200L, recording.duration)
        assertEquals(uri, recording.uri.toString())
        // Destination changes affect new recordings; old entries remain discoverable.
        preferences.storageTree = null
        assertEquals(recording, DocumentRecordings.list(app).single())
    }

    @Test fun writeFailureRollsBackDocumentAndDoesNotPublishAnEntry() {
        provider.failWrite = true
        val source = audio()
        assertThrows(Exception::class.java) {
            DocumentRecordings.save(app, tree, source, "audio/mp4")
        }
        assertTrue(provider.files.isEmpty())
        assertTrue(DocumentRecordings.list(app).isEmpty())
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), source.readBytes())
    }

    @Test fun trashThenRestoreKeepsAudioAndMarkersUntilPermanentDeletion() = runBlocking {
        val uri = Uri.parse(DocumentRecordings.save(app, tree, audio(), "audio/mp4"))
        val marks = listOf(Marker(1000, MarkerType.IMPORTANT), Marker(2000, MarkerType.SEGMENT))
        preferences.saveMarkers(uri.toString(), marks)
        assertTrue(RecordingsViewModel(app).deleteRecordings(uri))
        assertTrue(DocumentRecordings.list(app).isEmpty())
        assertEquals(uri, DocumentRecordings.list(app, true).single().uri)
        assertEquals(marks, preferences.getMarkers(uri.toString()))
        assertTrue(provider.files.values.single().exists())
        assertTrue(DocumentRecordings.setTrashed(app, uri, false))
        assertEquals(uri, DocumentRecordings.list(app).single().uri)
        assertEquals(marks, preferences.getMarkers(uri.toString()))
        assertTrue(DocumentRecordings.deleteForever(app, uri))
        assertTrue(provider.files.isEmpty())
        assertTrue(preferences.getMarkers(uri.toString()).isEmpty())
    }

    @Test fun providerRenameThatChangesUriMovesMarkerKeys() {
        val uri = Uri.parse(DocumentRecordings.save(app, tree, audio(), "audio/mp4"))
        val marks = listOf(Marker(1000, MarkerType.IMPORTANT))
        preferences.saveMarkers(uri.toString(), marks)
        preferences.lastItemUri = uri
        assertTrue(DocumentRecordings.rename(app, uri, "renamed.m4a"))
        val renamed = DocumentRecordings.list(app).single()
        assertNotEquals(uri, renamed.uri)
        assertEquals("renamed.m4a", renamed.title)
        assertEquals(marks, preferences.getMarkers(renamed.uri.toString()))
        assertTrue(preferences.getMarkers(uri.toString()).isEmpty())
        assertEquals(renamed.uri, preferences.lastItemUri)
    }

    class TestDocuments(private val directory: File) : DocumentsProvider() {
        val files = linkedMapOf<String, File>()
        var lastParent = ""
        var created = 0
        var failWrite = false
        override fun onCreate() = true
        override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(arrayOf("root_id"))
        override fun queryChildDocuments(parent: String, projection: Array<out String>?, sort: String?): Cursor =
            MatrixCursor(projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)).apply {
                files.forEach { (id, file) -> addRow(columnNames.map {
                    when (it) {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID -> id
                        OpenableColumns.DISPLAY_NAME -> file.name
                        OpenableColumns.SIZE -> file.length()
                        else -> null
                    }
                }) }
            }
        override fun queryDocument(id: String, projection: Array<out String>?): Cursor =
            MatrixCursor(projection ?: arrayOf(OpenableColumns.DISPLAY_NAME)).apply {
                files[id]?.let { file -> addRow(columnNames.map {
                    when (it) {
                        OpenableColumns.DISPLAY_NAME -> file.name
                        OpenableColumns.SIZE -> file.length()
                        else -> id
                    }
                }) }
            }
        override fun createDocument(parent: String, mime: String, name: String): String {
            lastParent = parent
            created++
            val id = "$parent/$name"
            files[id] = File(directory, name).apply { writeBytes(byteArrayOf()) }
            return id
        }
        override fun openDocument(id: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
            if (failWrite && mode.contains("w")) throw FileNotFoundException("Simulated write failure")
            return ParcelFileDescriptor.open(files[id] ?: throw FileNotFoundException(id), ParcelFileDescriptor.parseMode(mode))
        }
        override fun deleteDocument(id: String) { files.remove(id)?.delete() }
        override fun renameDocument(id: String, name: String): String {
            val file = files.remove(id)!!
            val renamed = File(directory, name)
            check(file.renameTo(renamed))
            val next = "chosen/$name"
            files[next] = renamed
            return next
        }
        override fun isChildDocument(parent: String, document: String) = document.startsWith("$parent/")
    }
}
