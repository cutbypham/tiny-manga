package com.cutbypham.tinymanga

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import java.io.OutputStream

data class SafEntry(
    val docId: String,
    val name: String,
    val mime: String,
    val size: Long,
    val lastModified: Long
)

/**
 * Mihon-style unified Storage Location manager.
 *
 * Uses a user-selected custom SAF folder (e.g. `Documents/manga`) for both
 * `autobackup/` and `downloads/<Manga>/<Chapter>.cbz`.
 */
object StorageManager {
    private const val PREFS_NAME = "tiny_manga_prefs"
    private const val KEY_STORAGE_TREE_URI = "storage_tree_uri"
    private const val LEGACY_KEY_BACKUP_TREE_URI = "auto_backup_tree_uri"

    const val DIR_AUTOBACKUP = "autobackup"
    const val DIR_DOWNLOADS = "downloads"

    fun getStorageTreeUri(context: Context): Uri? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_STORAGE_TREE_URI, null)
            ?: prefs.getString(LEGACY_KEY_BACKUP_TREE_URI, null)?.also { legacy ->
                prefs.edit().putString(KEY_STORAGE_TREE_URI, legacy).remove(LEGACY_KEY_BACKUP_TREE_URI).apply()
            }
            ?: return null
        return runCatching { Uri.parse(raw) }.getOrNull()
    }

    fun setStorageTreeUri(context: Context, uri: Uri?) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(LEGACY_KEY_BACKUP_TREE_URI)
            .apply {
                if (uri == null) remove(KEY_STORAGE_TREE_URI)
                else putString(KEY_STORAGE_TREE_URI, uri.toString())
            }
            .apply()
    }

    fun hasStorageFolder(context: Context): Boolean = getStorageTreeUri(context) != null

    fun getStorageLabel(context: Context): String {
        val tree = getStorageTreeUri(context)
        if (tree != null) {
            val seg = tree.lastPathSegment?.substringAfter(':')?.ifBlank { null }
            return seg ?: "Custom folder"
        }
        return "Not set"
    }

    fun sanitizeSegment(name: String): String {
        val cleaned = name
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim(' ', '.')
        if (cleaned.length <= 100 && cleaned.toByteArray(Charsets.UTF_8).size <= 180) {
            return cleaned.ifBlank { "untitled" }
        }
        val sb = StringBuilder()
        var bytes = 0
        for (ch in cleaned) {
            val chStr = ch.toString()
            val chBytes = chStr.toByteArray(Charsets.UTF_8).size
            if (bytes + chBytes > 170) break
            sb.append(ch)
            bytes += chBytes
        }
        val prefix = sb.toString().trim(' ', '.').ifBlank { "untitled" }
        return "${prefix}_${shortHash6(name)}"
    }

    private fun shortHash6(input: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        val out = CharArray(6)
        for (i in 0 until 3) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    fun ensureSubfolders(context: Context) {
        val treeUri = getStorageTreeUri(context) ?: return
        runCatching {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            findOrCreateSubdir(context, treeUri, rootDocId, DIR_AUTOBACKUP)
            findOrCreateSubdir(context, treeUri, rootDocId, DIR_DOWNLOADS)
        }.onFailure {
            Log.w("TinyMangaStorage", "Failed creating subfolders in custom storage location", it)
        }
    }

    fun listChildren(context: Context, treeUri: Uri, parentDocId: String): List<SafEntry> {
        val resolver = context.contentResolver
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val out = mutableListOf<SafEntry>()
        runCatching {
            resolver.query(childrenUri, cols, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2) ?: ""
                    val size = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                    val mod = if (cursor.isNull(4)) 0L else cursor.getLong(4)
                    out.add(SafEntry(docId, name, mime, size, mod))
                }
            }
        }
        return out
    }

    fun findSubdir(context: Context, treeUri: Uri, parentDocId: String, name: String): String? {
        return listChildren(context, treeUri, parentDocId)
            .firstOrNull {
                it.mime == DocumentsContract.Document.MIME_TYPE_DIR &&
                    it.name.equals(name, ignoreCase = true)
            }?.docId
    }

    fun findOrCreateSubdir(context: Context, treeUri: Uri, parentDocId: String, name: String): String? {
        findSubdir(context, treeUri, parentDocId, name)?.let { return it }
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val created = runCatching {
            DocumentsContract.createDocument(
                context.contentResolver,
                parentDocUri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                name
            )
        }.getOrNull() ?: return null
        return runCatching { DocumentsContract.getDocumentId(created) }.getOrNull()
    }

    fun findChildDocId(context: Context, treeUri: Uri, parentDocId: String, fileName: String): String? {
        return listChildren(context, treeUri, parentDocId)
            .firstOrNull {
                it.mime != DocumentsContract.Document.MIME_TYPE_DIR &&
                    it.name.equals(fileName, ignoreCase = true)
            }?.docId
    }

    fun saveImageToFolder(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        fileName: String,
        bytes: ByteArray
    ): Uri? {
        val resolver = context.contentResolver
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)

        // Staging write so the previous valid file is never destroyed on failure
        val stagingName = "$fileName.part"
        val stagingUri = DocumentsContract.createDocument(resolver, parentDocUri, "image/jpeg", stagingName)
            ?: return null
        resolver.openOutputStream(stagingUri)?.use { out ->
            out.write(bytes)
            out.flush()
        } ?: error("Cannot open staging stream for $stagingName")

        // Delete old if exists
        findChildDocId(context, treeUri, parentDocId, fileName)?.let { oldId ->
            runCatching {
                DocumentsContract.deleteDocument(
                    resolver,
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, oldId)
                )
            }
        }

        // Create final document
        val docUri = DocumentsContract.createDocument(resolver, parentDocUri, "image/jpeg", fileName)
            ?: return null
        resolver.openOutputStream(docUri)?.use { out ->
            resolver.openInputStream(stagingUri)?.use { input ->
                input.copyTo(out, bufferSize = 64 * 1024)
            }
            out.flush()
        } ?: error("Cannot open final stream for $fileName")

        // Clean up staging
        findChildDocId(context, treeUri, parentDocId, stagingName)?.let { stagingId ->
            runCatching {
                DocumentsContract.deleteDocument(
                    resolver,
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, stagingId)
                )
            }
        }

        return docUri
    }

    fun createOrReplaceFile(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        fileName: String,
        mimeType: String,
        writer: (OutputStream) -> Unit
    ): Uri? {
        val resolver = context.contentResolver
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)

        // Write to a staging ".part" document first so the previous valid file is
        // never destroyed if the create/write fails (low disk, revoked grant, etc.).
        val stagingName = "$fileName.part"
        val stagingUri = DocumentsContract.createDocument(resolver, parentDocUri, mimeType, stagingName)
            ?: return null
        resolver.openOutputStream(stagingUri)?.use { out ->
            writer(out)
            out.flush()
        } ?: error("Cannot open SAF output stream for $stagingName")

        // Only now delete the old document — staging is verified complete.
        findChildDocId(context, treeUri, parentDocId, fileName)?.let { oldId ->
            runCatching {
                DocumentsContract.deleteDocument(
                    resolver,
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, oldId)
                )
            }
        }

        // Create final document and copy from staging.
        val docUri = DocumentsContract.createDocument(resolver, parentDocUri, mimeType, fileName)
            ?: return null
        resolver.openOutputStream(docUri)?.use { out ->
            resolver.openInputStream(stagingUri)?.use { input ->
                input.copyTo(out, bufferSize = 64 * 1024)
            }
            out.flush()
        } ?: error("Cannot open SAF output stream for $fileName")

        // Clean up staging document.
        findChildDocId(context, treeUri, parentDocId, stagingName)?.let { stagingId ->
            runCatching {
                DocumentsContract.deleteDocument(
                    resolver,
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, stagingId)
                )
            }
        }

        return docUri
    }
}
