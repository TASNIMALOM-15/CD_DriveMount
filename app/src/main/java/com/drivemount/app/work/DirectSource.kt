package com.drivemount.app.work

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.drivemount.app.ui.browser.hasStorageAccess
import java.io.File

/**
 * বাছাই করা content URI-র আসল ফাইল-পথ (সব-ফাইল-অ্যাক্সেস থাকলে), যাতে rclone সরাসরি পড়তে পারে
 * এবং ক্যাশে পুরো কপি বানাতে না হয়। না পেলে/মিলে না গেলে null; তখন আগের মতো কপি হয়।
 */
object DirectSource {
    fun resolve(ctx: Context, uri: Uri): File? = try {
        if (!hasStorageAccess(ctx)) null else {
            val f = pathOf(ctx, uri)
            if (f == null || !f.isFile || !f.canRead()) null else {
                val expected = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                    ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
                if (expected != null && expected != f.length()) null else f
            }
        }
    } catch (_: Exception) {
        null
    }

    private fun pathOf(ctx: Context, uri: Uri): File? {
        if (uri.scheme == "file") return uri.path?.let { File(it) }
        if (uri.scheme != "content") return null
        if (DocumentsContract.isDocumentUri(ctx, uri)) {
            val id = DocumentsContract.getDocumentId(uri)
            val i = id.indexOf(':')
            if (i < 0) return null
            return when (uri.authority) {
                "com.android.externalstorage.documents" -> {
                    val vol = id.substring(0, i)
                    val rel = id.substring(i + 1)
                    val base = if (vol.equals("primary", true)) Environment.getExternalStorageDirectory() else File("/storage/$vol")
                    File(base, rel)
                }
                "com.android.providers.media.documents" -> {
                    val num = id.substring(i + 1).toLongOrNull() ?: return null
                    dataColumn(ctx, ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), num))
                }
                else -> null
            }
        }
        return if (uri.authority == MediaStore.AUTHORITY) dataColumn(ctx, uri) else null
    }

    private fun dataColumn(ctx: Context, uri: Uri): File? =
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() }?.let { File(it) } else null
        }
}
