package com.cutbypham.tinymanga

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.Inflater
import java.util.zip.ZipFile

/**
 * Unified local comic source (CBZ archive or SAF image folder).
 * Streams pages on demand instead of extracting full archives to disk.
 */
interface ComicSource : Closeable {
    val title: String
    val pageCount: Int
    val hasFileCache: Boolean get() = false
    fun openPageStream(index: Int): InputStream?
    fun readPageBytes(index: Int): ByteArray? = openPageStream(index)?.use { it.readBytes() }
    fun getCachedPageFile(index: Int): File? = null
}

object ComicSourceLoader {
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "heic", "heif", "jxl")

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
        if (isTree) return FolderComicSource(context, uri)
        return runCatching { FileChannelZipComicSource(context, uri) }
            .getOrElse { CbzComicSource(context, uri) }
    }
}

/**
 * Zero-copy random-access ZIP reader over SAF ParcelFileDescriptor / FileChannel.
 * Reads only the Central Directory on open (~2ms instead of copying 16–40MB CBZs).
 */
private class FileChannelZipComicSource(context: Context, uri: Uri) : ComicSource {
    private data class Entry(
        val name: String,
        val method: Int,
        val compSize: Long,
        val uncompSize: Long,
        val localHeaderOffset: Long
    )

    override val title: String = ComicSourceLoader.getDisplayName(context, uri)
        .replace(Regex("\\.(cbz|zip)$", RegexOption.IGNORE_CASE), "")

    private val pfd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(uri, "r")
        ?: error("Cannot open FileDescriptor")
    private val channel: FileChannel = FileInputStream(pfd.fileDescriptor).channel
    private val entries: List<Entry>
    private val lock = Any()

    init {
        try {
            val fileSize = channel.size()
            if (fileSize < 22L) error("Archive too small")

            val tailSize = minOf(fileSize, 65557L).toInt()
            val tailStart = fileSize - tailSize
            val tailBytes = readExact(tailStart, tailSize)
            val eocdPos = findEocd(tailBytes) ?: error("ZIP EOCD not found")

            val eocd = ByteBuffer.wrap(tailBytes, eocdPos, tailBytes.size - eocdPos).order(ByteOrder.LITTLE_ENDIAN)
            val cdSize = eocd.getInt(12).toLong() and 0xFFFFFFFFL
            val cdOffset = eocd.getInt(16).toLong() and 0xFFFFFFFFL
            if (cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL || cdOffset + cdSize > fileSize) {
                error("ZIP64 or invalid central directory")
            }

            val cdBytes = readExact(cdOffset, cdSize.toInt())
            val cdBuf = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)
            val parsed = mutableListOf<Entry>()
            var p = 0
            while (p + 46 <= cdBytes.size) {
                val sig = cdBuf.getInt(p)
                if (sig != 0x02014b50) break
                val method = cdBuf.getShort(p + 10).toInt() and 0xFFFF
                val compSize = cdBuf.getInt(p + 20).toLong() and 0xFFFFFFFFL
                val uncompSize = cdBuf.getInt(p + 24).toLong() and 0xFFFFFFFFL
                val nameLen = cdBuf.getShort(p + 28).toInt() and 0xFFFF
                val extraLen = cdBuf.getShort(p + 30).toInt() and 0xFFFF
                val commentLen = cdBuf.getShort(p + 32).toInt() and 0xFFFF
                val localOff = cdBuf.getInt(p + 42).toLong() and 0xFFFFFFFFL
                val nameStart = p + 46
                if (nameStart + nameLen > cdBytes.size) break
                val name = String(cdBytes, nameStart, nameLen, Charsets.UTF_8)
                if (!name.endsWith('/') && ComicSourceLoader.isImageName(name) && (method == 0 || method == 8)) {
                    parsed.add(Entry(name, method, compSize.coerceIn(0, 64L * 1024L * 1024L), uncompSize.coerceIn(0, 64L * 1024L * 1024L), localOff))
                }
                p = nameStart + nameLen + extraLen + commentLen
            }
            if (parsed.isEmpty()) error("No supported image entries in ZIP")
            entries = parsed.sortedWith(compareBy(NaturalSort) { it.name })
        } catch (t: Throwable) {
            runCatching { channel.close() }
            runCatching { pfd.close() }
            throw t
        }
    }

    private fun readExact(offset: Long, length: Int): ByteArray {
        val out = ByteArray(length)
        val buf = ByteBuffer.wrap(out)
        var pos = offset
        while (buf.hasRemaining()) {
            val n = channel.read(buf, pos)
            if (n <= 0) error("Unexpected EOF at $pos")
            pos += n
        }
        return out
    }

    private fun findEocd(tail: ByteArray): Int? {
        for (i in tail.size - 22 downTo 0) {
            if (tail[i] == 0x50.toByte() &&
                tail[i + 1] == 0x4b.toByte() &&
                tail[i + 2] == 0x05.toByte() &&
                tail[i + 3] == 0x06.toByte()
            ) {
                return i
            }
        }
        return null
    }

    override val pageCount: Int
        get() = entries.size

    override fun readPageBytes(index: Int): ByteArray? {
        val entry = entries.getOrNull(index) ?: return null
        val compBytes = synchronized(lock) {
            val lhBytes = readExact(entry.localHeaderOffset, 30)
            val lh = ByteBuffer.wrap(lhBytes).order(ByteOrder.LITTLE_ENDIAN)
            if (lh.getInt(0) != 0x04034b50) error("Invalid local file header")
            val nameLen = lh.getShort(26).toInt() and 0xFFFF
            val extraLen = lh.getShort(28).toInt() and 0xFFFF
            val dataOffset = entry.localHeaderOffset + 30L + nameLen + extraLen
            readExact(dataOffset, entry.compSize.toInt())
        }
        if (entry.method == 0) return compBytes
        val inflater = Inflater(true)
        return try {
            inflater.setInput(compBytes)
            val out = ByteArrayOutputStream(entry.uncompSize.toInt().coerceIn(4096, 8 * 1024 * 1024))
            val tmp = ByteArray(16 * 1024)
            while (!inflater.finished()) {
                if (inflater.needsDictionary()) break
                val n = inflater.inflate(tmp)
                if (n > 0) out.write(tmp, 0, n)
                else if (inflater.needsInput()) break
            }
            out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    override fun openPageStream(index: Int): InputStream? {
        val bytes = readPageBytes(index) ?: return null
        return ByteArrayInputStream(bytes)
    }

    override fun close() {
        runCatching { channel.close() }
        runCatching { pfd.close() }
    }
}

private class CbzComicSource(context: Context, uri: Uri) : ComicSource {
    override val title: String = ComicSourceLoader.getDisplayName(context, uri)
        .replace(Regex("\\.(cbz|zip)$", RegexOption.IGNORE_CASE), "")

    private val tmpDir = File(context.cacheDir, "cbz_tmp").apply { mkdirs() }
    private val cachedArchive: File = File.createTempFile("comic_", ".cbz", tmpDir)
    private val zipFile: ZipFile
    private val entryNames: List<String>

    init {
        try {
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
        } catch (t: Throwable) {
            runCatching { cachedArchive.delete() }
            throw t
        }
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

internal class FolderComicSource(
    private val context: Context,
    private val treeUri: Uri
) : ComicSource {
    override val title: String
    private val pageUris: MutableList<Uri> = mutableListOf()
    private val docId: String

    init {
        docId = DocumentsContract.getTreeDocumentId(treeUri)
        refreshPages()
        title = docId.substringAfterLast('/').substringAfterLast(':').ifBlank { "Folder" }
    }

    /** Re-scan the folder for new pages (called while downloading in background). */
    fun refreshPages() {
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

        pageUris.clear()
        pageUris.addAll(entries.sortedWith(compareBy(NaturalSort) { it.first }).map { it.second })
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
