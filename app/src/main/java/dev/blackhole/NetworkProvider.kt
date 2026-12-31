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
                    // Consumers may treat a short read as EOF. A cache hit near the
                    // end of the window must continue into the next SMB read.
                    var copied = 0
                    val wanted = minOf(size.toLong(), item.size - offset).toInt()
                    while (copied < wanted) {
                        val position = offset + copied
                        if (position < start || position >= start + count) {
                            start = position
                            count = file!!.read(buffer, position, 0,
                                minOf(buffer.size.toLong(), item.size - position).toInt())
                            check(count > 0) { "Unexpected end of SMB file" }
                        }
                        val index = (position - start).toInt()
                        val n = minOf(wanted - copied, count - index)
                        buffer.copyInto(data, copied, index, index + n)
                        copied += n
                    }
                    return copied
                } catch (e: Exception) {
                    android.util.Log.w("BlackholeSMB", "Read failed: ${e.javaClass.simpleName}", e)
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
            android.util.Log.w("BlackholeSMB", "Read failed: ${e.javaClass.simpleName}", e)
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
