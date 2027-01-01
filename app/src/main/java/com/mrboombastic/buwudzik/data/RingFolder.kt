package com.mrboombastic.buwudzik.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import com.mrboombastic.buwudzik.audio.RingFile
import com.mrboombastic.buwudzik.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The user's ringtones: ordinary files in one folder of the phone, chosen once in Android's own window. The app sees only
 * that folder and needs no storage permission; the files stay when the app is removed.
 */
class RingFolder(private val context: Context, private val repo: SettingsRepository) {
    data class Ring(val uri: Uri, val name: String, val file: String, val ms: Long, val format: String?, /** false = a format only the clock plays */ val plays: Boolean)

    private val cr get() = context.contentResolver
    private val tree: Uri? get() = repo.ringFolder?.toUri()

    val chosen: Boolean get() = repo.ringFolder != null

    /** What the user sees for the folder: its last part ("Music/QingTools" → "QingTools"). */
    val label: String? get() = tree?.let { folderName(DocumentsContract.getTreeDocumentId(it)) }

    fun choose(uri: Uri) {
        val rights = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        cr.takePersistableUriPermission(uri, rights)
        val old = tree
        repo.ringFolder = uri.toString()
        if (old != null && old != uri) try { cr.releasePersistableUriPermission(old, rights) } catch (_: SecurityException) { /* gone already */ }
        AppLogger.i(TAG, "ringtones folder chosen")
    }

    /** The ringtones prepared by the app, by name (other sounds in the folder are left out); null = the folder can't be read any more. */
    suspend fun list(): List<Ring>? = withContext(Dispatchers.IO) {
        val t = tree ?: return@withContext emptyList()
        try {
            val kids = DocumentsContract.buildChildDocumentsUriUsingTree(t, DocumentsContract.getTreeDocumentId(t))
            val out = ArrayList<Ring>()
            val cursor = cr.query(kids, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null) ?: return@withContext null
            cursor.use { c ->
                while (c.moveToNext() && out.size < MOST) {
                    val file = c.getString(1) ?: continue
                    if (!file.endsWith("." + RingFile.EXTENSION, true)) continue
                    read(DocumentsContract.buildDocumentUriUsingTree(t, c.getString(0)), file)?.let { out.add(it) }
                }
            }
            AppLogger.i(TAG, "ringtones folder: ${out.size} ringtones")
            out.sortedBy { it.name.lowercase() }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            AppLogger.w(TAG, "ringtones folder can't be read: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun read(uri: Uri, file: String): Ring? {
        val name = file.substringBeforeLast('.')
        val head = ByteArray(128)
        val n = try { cr.openInputStream(uri)?.use { s -> var at = 0; while (at < head.size) { val k = s.read(head, at, head.size - at); if (k < 0) break; at += k }; at } ?: 0 }
            catch (e: Exception) { AppLogger.w(TAG, "a file can't be read: ${e.javaClass.simpleName}"); return null }
        if (n < RingFile.HEADER || RingFile.soundLength(head) == null) { AppLogger.w(TAG, "not a ringtone, left out"); return null }
        val r = RingFile(head.copyOf(RingFile.HEADER), name)
        return Ring(uri, name, file, r.durationMs, r.format?.short, r.codec in PLAYS)
    }

    /** The whole file; null = damaged. */
    suspend fun open(ring: Ring): RingFile? = withContext(Dispatchers.IO) {
        cr.openInputStream(ring.uri)?.use { it.readBytes() }?.let { RingFile.parse(it) }.also { AppLogger.i(TAG, "ringtone opened, in order: ${it != null}") }
    }

    /** Keeps it as a new file; Android adds a number when the name is taken. */
    suspend fun save(ring: RingFile) = withContext(Dispatchers.IO) {
        val t = tree ?: throw IllegalStateException("no folder")
        val bytes = ring.toBytes()
        val dir = DocumentsContract.buildDocumentUriUsingTree(t, DocumentsContract.getTreeDocumentId(t))
        val doc = DocumentsContract.createDocument(cr, dir, "application/octet-stream", "${fileName(ring.name)}.${RingFile.EXTENSION}")
            ?: throw java.io.IOException("the folder took no file")
        try { (cr.openOutputStream(doc, "w") ?: throw java.io.IOException("the file can't be written")).use { it.write(bytes) } }
        catch (e: Exception) { try { DocumentsContract.deleteDocument(cr, doc) } catch (_: Exception) { /* nothing left to clear */ }; throw e }
        AppLogger.i(TAG, "saved: ${ring.format}, ${bytes.size} bytes")
    }

    suspend fun rename(ring: Ring, name: String): Boolean = withContext(Dispatchers.IO) {
        try { DocumentsContract.renameDocument(cr, ring.uri, fileName(name) + "." + ring.file.substringAfterLast('.')); AppLogger.i(TAG, "renamed"); true }
        catch (e: Exception) { AppLogger.w(TAG, "not renamed: ${e.javaClass.simpleName}"); false }
    }

    suspend fun delete(ring: Ring): Boolean = withContext(Dispatchers.IO) {
        try { DocumentsContract.deleteDocument(cr, ring.uri).also { AppLogger.i(TAG, "deleted: $it") } }
        catch (e: Exception) { AppLogger.w(TAG, "not deleted: ${e.javaClass.simpleName}"); false }
    }

    companion object {
        private const val TAG = "RingFolder"
        private const val MOST = 300
        private val PLAYS = setOf(1, 2, 3, 4, 5, 8) // what RingFile.samples can turn back into sound
        /** Without what phones and computers don't take in file names. */
        internal fun fileName(name: String): String =
            name.map { if (it in "\\/:*?\"<>|" || it < ' ') ' ' else it }.joinToString("").replace(Regex(" +"), " ").trim(' ', '.').take(60).trim().ifEmpty { "Ringtone" }

        internal fun folderName(id: String): String = id.substringAfterLast(':').trim('/').substringAfterLast('/').ifEmpty { id.substringBefore(':') }
    }
}
