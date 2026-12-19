package `is`.xyz.mpv

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import `is`.xyz.mpv.net.SealedBytes
import `is`.xyz.mpv.net.SecureFiles
import `is`.xyz.mpv.net.Share
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.SecretKey

internal enum class DirectoryType(val label: String) { LOCAL("本地"), SMB("SMB"), DAV("WebDAV") }

// Network history refers to the favorite instead of copying its credentials.
internal data class DirectoryOrigin(
    val type: DirectoryType, val address: String, val title: String,
    val path: List<String> = emptyList(), val favorite: String = "", val login: Boolean = false
) {
    fun matches(share: Share) = type != DirectoryType.LOCAL && share.id == favorite &&
        share.smb == (type == DirectoryType.SMB) && share.url == address

    companion object {
        fun network(share: Share, path: List<String>) = DirectoryOrigin(
            if (share.smb) DirectoryType.SMB else DirectoryType.DAV, share.url,
            path.lastOrNull() ?: share.title, path, share.id,
            share.user.isNotEmpty() || share.password.isNotEmpty())
    }
}

internal data class VideoRef(val name: String, val documentId: String = "")

internal data class DirectoryRecord(
    val origin: DirectoryOrigin, val videos: List<VideoRef>,
    val index: Int = 0, val id: String = UUID.randomUUID().toString()
) {
    init { require(index in videos.indices) }

    // A separate cursor avoids rewriting an entire season on each episode change.
    fun withCursor(cursor: String?): DirectoryRecord {
        val pos = cursor?.substringAfter(':')?.toIntOrNull() ?: return this
        return if (cursor.substringBefore(':') == id && pos in videos.indices) copy(index = pos) else this
    }

    fun encode(key: SecretKey): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use(::writeTo)
        return SealedBytes.encrypt(bytes.toByteArray(), "playlist", key)
    }

    fun writeTo(out: DataOutputStream) {
        out.writeByte(1)
        out.writeUTF(id)
        out.writeInt(index)
        with(origin) {
            out.writeUTF(type.name)
            out.writeUTF(address)
            out.writeUTF(title)
            out.writeUTF(favorite)
            out.writeBoolean(login)
            out.writeInt(path.size)
            path.forEach(out::writeUTF)
        }
        out.writeInt(videos.size)
        videos.forEach { out.writeUTF(it.name); out.writeUTF(it.documentId) }
    }

    companion object {
        fun rescanIndex(videos: List<VideoRef>, previous: VideoRef?): Int {
            if (previous == null) return 0
            return videos.indexOfFirst {
                if (previous.documentId.isNotEmpty()) it.documentId == previous.documentId
                else it.name == previous.name
            }.coerceAtLeast(0)
        }

        fun decode(bytes: ByteArray, key: SecretKey): DirectoryRecord {
            val plain = SealedBytes.decrypt(bytes, "playlist", key)
            return DataInputStream(ByteArrayInputStream(plain)).use(::readFrom)
        }

        fun readFrom(input: DataInputStream): DirectoryRecord {
            require(input.readUnsignedByte() == 1)
            val id = input.readUTF()
            val index = input.readInt()
            val type = DirectoryType.valueOf(input.readUTF())
            val url = input.readUTF()
            val title = input.readUTF()
            val favorite = input.readUTF()
            val login = input.readBoolean()
            val path = List(input.readInt().also { require(it in 0..4096 && it <= input.available() / 2) }) { input.readUTF() }
            val videos = List(input.readInt().also { require(it in 1..input.available() / 4) }) { VideoRef(input.readUTF(), input.readUTF()) }
            return DirectoryRecord(DirectoryOrigin(type, url, title, path, favorite, login), videos, index, id)
        }
    }
}

internal object DirectoryHistory {
    private const val LIST = "00000000-0000-0000-0000-000000000001"
    private const val CURSOR = "00000000-0000-0000-0000-000000000002"
    private const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
    private val worker = Executors.newSingleThreadExecutor()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private fun files(app: Context) = SecureFiles(app, "directory-history")
    private fun readList(files: SecureFiles) = files.read(LIST, DirectoryRecord::decode)
    private fun DirectoryRecord.localTree() = origin.takeIf { it.type == DirectoryType.LOCAL }
        ?.let { Uri.parse(it.address) }

    fun read(app: Context, done: (Result<DirectoryRecord?>) -> Unit) {
        worker.execute {
            val result = runCatching {
                val files = files(app)
                if (LIST !in files.ids()) return@runCatching null
                val record = readList(files)
                val cursor = runCatching { files.read(CURSOR) { bytes, key ->
                    SealedBytes.decrypt(bytes, "cursor", key).decodeToString()
                } }.getOrNull()
                record.withCursor(cursor)
            }
            main.post { done(result) }
        }
    }

    private fun release(app: Context, tree: Uri?) {
        if (tree != null) runCatching { app.contentResolver.releasePersistableUriPermission(tree, READ) }
    }

    fun clear(app: Context, done: () -> Unit) {
        worker.execute {
            val files = files(app)
            val tree = runCatching { readList(files).localTree() }.getOrNull()
            files.delete(LIST)
            files.delete(CURSOR)
            release(app, tree)
            main.post(done)
        }
    }

    // A restored tree needs a fresh user grant on first use. Keep the list until then.
    fun restoreBackup(app: Context, record: DirectoryRecord, done: (Boolean) -> Unit) {
        worker.execute {
            val ok = runCatching {
                val files = files(app)
                val previous = runCatching { readList(files).localTree() }.getOrNull()
                files.write(LIST, record.copy(id = UUID.randomUUID().toString())::encode)
                files.delete(CURSOR)
                if (previous != record.localTree()) release(app, previous)
            }.isSuccess
            main.post { done(ok) }
        }
    }

    fun save(app: Context, record: DirectoryRecord) {
        worker.execute {
            val files = files(app)
            val old = runCatching { readList(files).localTree() }.getOrNull()
            val tree = record.localTree()
            runCatching {
                if (tree != null && app.contentResolver.persistedUriPermissions.none {
                        it.uri == tree && it.isReadPermission
                    }) {
                    app.contentResolver.takePersistableUriPermission(tree, READ)
                }
                files.write(LIST, record::encode)
                if (old != tree) release(app, old)
            }.onFailure {
                if (old != tree) release(app, tree)
                main.post { Toast.makeText(app, "无法保存此目录的播放历史，本次仍可播放", Toast.LENGTH_LONG).show() }
            }
        }
    }

    fun position(app: Context, id: String, index: Int) {
        worker.execute {
            runCatching {
                files(app).write(CURSOR) { key ->
                    SealedBytes.encrypt("$id:$index".toByteArray(), "cursor", key)
                }
            }
        }
    }
}
