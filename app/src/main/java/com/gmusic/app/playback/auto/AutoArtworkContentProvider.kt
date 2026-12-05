package com.gmusic.app.playback.auto

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Read-only [ContentProvider] serving cached Android Auto artwork files via lightweight
 * `content://com.gmusic.app.artwork/<filename>` URIs instead of embedding raw Bitmap/byte-array
 * payloads into Binder IPC lists (preventing `truncateListBySize` and `TransactionTooLargeException`).
 */
class AutoArtworkContentProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") {
            throw SecurityException("AutoArtworkContentProvider is read-only")
        }
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        val fileName = uri.lastPathSegment
            ?.takeIf { it.isNotBlank() && !it.contains("..") && !it.contains('/') && !it.contains('\\') }
            ?: throw FileNotFoundException("Invalid artwork URI: $uri")

        val baseDir = File(ctx.cacheDir, CACHE_DIR_NAME).canonicalFile
        val targetFile = File(baseDir, fileName).canonicalFile
        if (targetFile.parentFile != baseDir || !targetFile.isFile) {
            throw FileNotFoundException("Artwork not found: $fileName")
        }
        return ParcelFileDescriptor.open(targetFile, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String {
        val name = uri.lastPathSegment.orEmpty()
        return if (name.endsWith(".webp", ignoreCase = true)) "image/webp" else "image/jpeg"
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        const val AUTHORITY = "com.gmusic.app.artwork"
        const val CACHE_DIR_NAME = "auto_artwork_cache"

        fun buildContentUri(fileName: String): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath(fileName)
                .build()
    }
}
