package com.georgevm.photobooth.controller

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/** Lends the photos being shared to the app they're shared with. Read only, and only when granted. */
class SharedPhotos : ContentProvider() {
    override fun onCreate() = true

    private fun file(uri: Uri): File? {
        val name = uri.lastPathSegment?.takeIf { NAME.matches(it) } ?: return null
        return File(folder(context!!), name).takeIf { it.isFile }
    }

    override fun getType(uri: Uri) = "image/jpeg"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read only")
        return ParcelFileDescriptor.open(
            file(uri) ?: throw FileNotFoundException(uri.toString()), ParcelFileDescriptor.MODE_READ_ONLY
        )
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?,
    ): Cursor? {
        val file = file(uri) ?: return null
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val values = columns.map {
            when (it) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        return MatrixCursor(columns, 1).apply { addRow(values) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0

    companion object {
        val NAME = Regex("[A-Za-z0-9_-]{1,80}\\.jpg")

        fun folder(context: Context) = File(context.cacheDir, "shared")

        fun uri(context: Context, name: String): Uri =
            Uri.Builder().scheme("content").authority(context.packageName + ".photos").appendPath(name).build()
    }
}
