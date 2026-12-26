package dev.blackhole

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.google.gson.Gson
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.*
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as RemoteFile
import java.io.Closeable
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

const val NETWORK_AUTHORITY = "dev.blackhole.smb"
val Uri.network get() = scheme == "content" && authority == NETWORK_AUTHORITY

class Server(val id: String = UUID.randomUUID().toString(), val host: String, val port: Int,
             val share: String, val user: String, val password: String, val domain: String,
             val encrypted: Boolean = false) {
    val label get() = "$host/$share"
    init {
        require(host.isNotBlank() && host.none { it in "/\\@?#" } && port in 1..65535)
        require(segment(share) && user.isNotBlank())
    }
}

// The queue and content URIs only contain a random profile ID, never a password.
object Shares {
    private const val alias = "blackhole.smb.v1"
    private val gson = Gson()
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("shares", Context.MODE_PRIVATE)
    @Synchronized private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    fun remember(ctx: Context, server: Server) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(server.id.toByteArray())
        val sealed = cipher.iv + cipher.doFinal(gson.toJson(server).toByteArray())
        check(prefs(ctx).edit().putString(server.id, Base64.encodeToString(sealed, Base64.NO_WRAP)).commit())
    }
    fun get(ctx: Context, id: String): Server {
        val data = Base64.decode(checkNotNull(prefs(ctx).getString(id, null)), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, 12))
        cipher.updateAAD(id.toByteArray())
        return gson.fromJson(String(cipher.doFinal(data, 12, data.size - 12)), Server::class.java)
    }
    fun list(ctx: Context) = prefs(ctx).all.keys.mapNotNull { runCatching { get(ctx, it) }.getOrNull() }
    fun forget(ctx: Context, id: String) { prefs(ctx).edit().remove(id).apply() }
}

fun segment(name: String) = name.isNotBlank() && name != "." && name != ".." &&
    name.none { it in "/\\:" || it.code < 32 }
fun childPath(parent: String, name: String): String {
    require(segment(name))
    return if (parent.isEmpty()) name else "$parent\\$name"
}

data class NetworkItem(val name: String, val folder: Boolean, val size: Long, val changed: Long)
data class RemotePath(val id: String, val path: String, val size: Long, val changed: Long) {
    init { require(path.split('\\').all(::segment)) }
    val name get() = path.substringAfterLast('\\')
    val parent get() = path.substringBeforeLast('\\', "")
    val uri: Uri get() = Uri.Builder().scheme("content").authority(NETWORK_AUTHORITY)
        .appendPath(id).appendPath(path).appendQueryParameter("n", size.toString())
        .appendQueryParameter("t", changed.toString()).build()
}
fun Uri.remote(): RemotePath {
    require(network && pathSegments.size == 2)
    return RemotePath(pathSegments.first(), pathSegments.last(), getQueryParameter("n")!!.toLong(),
        getQueryParameter("t")!!.toLong())
}

class NetworkDisk(val server: Server) : Closeable {
    private val client = SMBClient(SmbConfig.builder().withSigningRequired(true)
        .apply {
            if (server.encrypted) withDialects(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0)
        }
        .withEncryptData(server.encrypted).withTimeout(30, TimeUnit.SECONDS)
        .withSoTimeout(45, TimeUnit.SECONDS).build())
    private val disk: DiskShare by lazy {
        val auth = AuthenticationContext(server.user, server.password.toCharArray(), server.domain)
        val session = client.connect(server.host, server.port).authenticate(auth)
        check(!session.isGuest) { "Guest connections are disabled." }
        check(!server.encrypted || session.shouldEncryptData()) { "The server did not negotiate SMB 3 encryption." }
        session.connectShare(server.share) as DiskShare
    }
    override fun close() = client.close()

    fun list(folder: String): List<NetworkItem> {
        require(folder.isEmpty() || folder.split('\\').all(::segment))
        return disk.list(folder).asSequence().filter { segment(it.fileName) && it.fileAttributes and 1024L == 0L }
            .map { NetworkItem(it.fileName, it.fileAttributes and 16L != 0L, it.endOfFile,
                it.lastWriteTime.windowsTimeStamp) }
            .filter { it.folder || it.name.substringAfterLast('.').lowercase() in extensions }
            .sortedWith(compareBy<NetworkItem> { !it.folder }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            .toList()
    }

    private fun metadata(path: String): RemotePath {
        val info = disk.getFileInformation(path)
        return RemotePath(server.id, path, info.standardInformation.endOfFile,
            info.basicInformation.lastWriteTime.windowsTimeStamp)
    }
    fun open(item: RemotePath): RemoteFile {
        require(item.id == server.id)
        val file = disk.openFile(item.path, setOf(AccessMask.GENERIC_READ), null,
            setOf(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_DELETE),
            SMB2CreateDisposition.FILE_OPEN, null)
        try {
            val info = file.fileInformation
            check(info.standardInformation.endOfFile == item.size &&
                info.basicInformation.lastWriteTime.windowsTimeStamp == item.changed) {
                "The network file changed. Select it again."
            }
            return file
        } catch (e: Exception) {
            file.close()
            throw e
        }
    }

    fun save(clip: Clip, file: File, crc: CRC32?, active: () -> Unit, progress: (Int) -> Unit): Saved {
        val item = clip.uri.remote()
        require(item.id == server.id)
        val replace = clip.overwrite && item.name.endsWith(".mp4", true)
        val temp = childPath(item.parent, ".blackhole-${UUID.randomUUID()}.part")
        val target = if (replace) item.path else {
            val name = clip.config.filename(clip.name).removeSuffix(".mp4")
            generateSequence(0) { it + 1 }.map {
                childPath(item.parent, if (it == 0) "$name.mp4" else "$name ($it).mp4")
            }.take(1000).first { !it.equals(item.path, true) && !disk.fileExists(it) }
        }
        active()
        val upload = disk.openFile(temp, setOf(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE,
            AccessMask.DELETE), null, setOf(SMB2ShareAccess.FILE_SHARE_READ), SMB2CreateDisposition.FILE_CREATE, null)
        var committing = false
        upload.use { handle ->
            try {
                val block = ByteArray(256 * 1024)
                val hash = MessageDigest.getInstance("SHA-256")
                var offset = 0L
                file.inputStream().use { input ->
                    while (true) {
                        active()
                        val n = input.read(block)
                        if (n < 0) break
                        check(handle.write(block, offset, 0, n) == n.toLong())
                        hash.update(block, 0, n)
                        crc?.update(block, 0, n)
                        offset += n
                        progress((offset * 50 / file.length()).toInt())
                    }
                }
                handle.flush()
                val expected = hash.digest()
                check(handle.fileInformation.standardInformation.endOfFile == file.length())
                offset = 0L
                while (offset < file.length()) {
                    active()
                    val n = handle.read(block, offset, 0, minOf(block.size.toLong(), file.length() - offset).toInt())
                    check(n > 0)
                    hash.update(block, 0, n)
                    offset += n
                    progress(50 + (offset * 49 / file.length()).toInt())
                }
                check(expected.contentEquals(hash.digest())) { "The network copy failed verification." }
                active()
                // Never truncate or delete the original. The server commits one same-folder rename.
                if (replace) check(metadata(item.path) == item) { "The network file changed. Select it again." }
                committing = true
                handle.rename(target, replace)
            } catch (e: Exception) {
                // A lost reply after rename is ambiguous. Never delete via that handle.
                if (!committing) runCatching { handle.deleteOnClose() }
                throw e
            }
        }
        return Saved(metadata(target).uri, if (replace) "\nBlackhole replaced the SMB original."
            else "\nSaved to ${server.share}/${target.replace('\\', '/')}")
    }

    private companion object {
        val extensions = "mp4 m4v mkv avi mov webm mpg mpeg ts mts m2ts 3gp wmv flv ogv vob av1".split(" ").toSet()
    }
}
