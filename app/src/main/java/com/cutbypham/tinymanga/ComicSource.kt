package com.cutbypham.tinymanga

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * Unified local comic source (CBZ archive or SAF image folder).
 * Streams pages on demand instead of extracting full archives to disk.
 */
interface ComicSource : Closeable {
    val title: String
    val pageCount: Int
    fun openPageStream(index: Int): InputStream?
    fun readPageBytes(index: Int): ByteArray? = openPageStream(index)?.use { it.readBytes() }
}

object ComicSourceLoader {
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")

    fun isImageName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in IMAGE_EXTENSIONS
    }

    fun getDisplayName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: "comic"
    }

    fun open(context: Context, uri: Uri, isTree: Boolean): ComicSource {
        return if (isTree) {
            FolderComicSource(context, uri)
        } else {
            CbzComicSource(context, uri)
        }
    }
}

private class CbzComicSource(context: Context, uri: Uri) : ComicSource {
    override val title: String = ComicSourceLoader.getDisplayName(context, uri)
        .replace(Regex("\\.(cbz|zip)$", RegexOption.IGNORE_CASE), "")

    // Copy SAF content URI to a single reusable cache file so ZipFile can seek randomly
    // without loading the entire archive into RAM or extracting every page.
    private val cachedArchive: File = File(context.cacheDir, "current_comic.cbz")
    private val zipFile: ZipFile
    private val entryNames: List<String>

    init {
        context.contentResolver.openInputStream(uri)?.use { input ->
            cachedArchive.outputStream().use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: error("Cannot open CBZ stream")

        zipFile = ZipFile(cachedArchive)
        entryNames = zipFile.entries().asSequence()
            .filter { !it.isDirectory && ComicSourceLoader.isImageName(it.name) }
            .map { it.name }
            .sortedWith(NaturalSort)
            .toList()
    }

    override val pageCount: Int
        get() = entryNames.size

    override fun openPageStream(index: Int): InputStream? {
        val name = entryNames.getOrNull(index) ?: return null
        val entry = zipFile.getEntry(name) ?: return null
        return zipFile.getInputStream(entry)
    }

    override fun close() {
        runCatching { zipFile.close() }
        runCatching { cachedArchive.delete() }
    }
}

private class FolderComicSource(
    private val context: Context,
    treeUri: Uri
) : ComicSource {
    override val title: String
    private val pageUris: List<Uri>

    init {
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val entries = mutableListOf<Pair<String, Uri>>()

        context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            ),
            null,
            null,
            null
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                val childId = cursor.getString(idIdx)
                val name = cursor.getString(nameIdx) ?: continue
                val mime = cursor.getString(mimeIdx) ?: ""
                if (mime.startsWith("image/") || ComicSourceLoader.isImageName(name)) {
                    val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    entries.add(name to fileUri)
                }
            }
        }

        pageUris = entries.sortedWith(compareBy(NaturalSort) { it.first }).map { it.second }
        title = docId.substringAfterLast('/').substringAfterLast(':').ifBlank { "Folder" }
    }

    override val pageCount: Int
        get() = pageUris.size

    override fun openPageStream(index: Int): InputStream? {
        val uri = pageUris.getOrNull(index) ?: return null
        return context.contentResolver.openInputStream(uri)
    }

    override fun close() {
        // Nothing to close for SAF folder URIs.
    }
}
