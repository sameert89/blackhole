package dev.blackhole

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.*
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import android.webkit.MimeTypeMap
import com.hierynomus.smbj.share.File as RemoteFile

/** Give the system picker consumers, Media3 and FFmpeg a seekable read-only descriptor. */
class NetworkProvider : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri) = MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(uri.remote().name.substringAfterLast('.').lowercase()) ?: "video/*"

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
        val item = uri.remote()
        val columns = projection?.toList() ?: listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns.toTypedArray()).apply {
            addRow(columns.map {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> item.name
                    OpenableColumns.SIZE -> item.size
                    "_id" -> item.path.hashCode()
                    "mime_type" -> getType(uri)
                    else -> null
                }
            })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode == "r")
        val ctx = checkNotNull(context)
        val item = uri.remote()
        val thread = HandlerThread("SMB reader").apply { start() }
        val callback = object : ProxyFileDescriptorCallback() {
            var disk: NetworkDisk? = null
            var file: RemoteFile? = null
            val buffer = ByteArray(256 * 1024)
            var start = -1L
            var count = 0
            override fun onGetSize() = item.size
            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                if (offset >= item.size) return 0
                try {
                    if (file == null) {
                        val connection = NetworkDisk(Shares.get(ctx, item.id))
                        disk = connection
                        file = connection.open(item)
                    }
                    if (offset < start || offset >= start + count) {
                        start = offset
                        count = file!!.read(buffer, offset, 0, minOf(buffer.size.toLong(), item.size - offset).toInt())
                        check(count > 0)
                    }
                    val index = (offset - start).toInt()
                    val n = minOf(size, count - index)
                    buffer.copyInto(data, 0, index, index + n)
                    return n
                } catch (e: Exception) {
                    android.util.Log.w("BlackholeSMB", "Read failed: ${e.javaClass.simpleName}")
                    count = 0
                    throw ErrnoException("SMB read", OsConstants.EIO, e)
                }
            }
            override fun onRelease() {
                runCatching { file?.close() }
                runCatching { disk?.close() }
                thread.quitSafely()
            }
        }
        return try {
            ctx.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY, callback, Handler(thread.looper))
        } catch (e: Exception) {
                    android.util.Log.w("BlackholeSMB", "Read failed: ${e.javaClass.simpleName}")
            thread.quitSafely()
            throw e
        }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
