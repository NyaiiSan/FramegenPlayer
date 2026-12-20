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

    fun sameDirectory(other: DirectoryOrigin) = type == other.type &&
        address.trimEnd('/') == other.address.trimEnd('/') && path == other.path

    fun writeTo(out: DataOutputStream) {
        out.writeUTF(type.name)
        out.writeUTF(address)
        out.writeUTF(title)
        out.writeUTF(favorite)
        out.writeBoolean(login)
        out.writeInt(path.size)
        path.forEach(out::writeUTF)
    }

    companion object {
        fun readFrom(input: DataInputStream): DirectoryOrigin {
            val type = DirectoryType.valueOf(input.readUTF())
            val url = input.readUTF()
            val title = input.readUTF()
            val favorite = input.readUTF()
            val login = input.readBoolean()
            val path = List(input.readInt().also { require(it in 0..4096 && it <= input.available() / 2) }) { input.readUTF() }
            return DirectoryOrigin(type, url, title, path, favorite, login)
        }

        fun network(share: Share, path: List<String>) = DirectoryOrigin(
            if (share.smb) DirectoryType.SMB else DirectoryType.DAV, share.url,
            path.lastOrNull() ?: share.title, path, share.id,
            share.user.isNotEmpty() || share.password.isNotEmpty())
    }
}

internal data class VideoRef(val name: String, val documentId: String = "") {
    fun matches(other: VideoRef) = if (documentId.isNotEmpty()) documentId == other.documentId else name == other.name
}

internal data class DirectoryRecord(
    val origin: DirectoryOrigin, val videos: List<VideoRef>,
    val index: Int = 0, val id: String = UUID.randomUUID().toString(), val positionMs: Long = 0
) {
    init { require(index in videos.indices && positionMs >= 0) }

    fun positionFor(video: VideoRef) = if (videos[index].matches(video)) positionMs else 0L

    // Only used to migrate the separate episode cursor from the single-directory format.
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
        out.writeByte(2)
        out.writeUTF(id)
        out.writeInt(index)
        out.writeLong(positionMs)
        origin.writeTo(out)
        out.writeInt(videos.size)
        videos.forEach { out.writeUTF(it.name); out.writeUTF(it.documentId) }
    }

    companion object {
        fun rescanIndex(videos: List<VideoRef>, previous: VideoRef?): Int {
            if (previous == null) return 0
            return videos.indexOfFirst(previous::matches).coerceAtLeast(0)
        }

        fun decode(bytes: ByteArray, key: SecretKey): DirectoryRecord {
            val plain = SealedBytes.decrypt(bytes, "playlist", key)
            return DataInputStream(ByteArrayInputStream(plain)).use(::readFrom)
        }

        fun readFrom(input: DataInputStream): DirectoryRecord {
            val version = input.readUnsignedByte().also { require(it in 1..2) }
            val id = input.readUTF()
            val index = input.readInt()
            val positionMs = if (version >= 2) input.readLong() else 0L
            val origin = DirectoryOrigin.readFrom(input)
            val videos = List(input.readInt().also { require(it in 1..input.available() / 4) }) { VideoRef(input.readUTF(), input.readUTF()) }
            return DirectoryRecord(origin, videos, index, id, positionMs)
        }
    }
}

// Only this small index is needed to display the home screen and advance episodes.
internal data class HistoryEntry(
    val id: String, val origin: DirectoryOrigin, val index: Int, val count: Int, val name: String,
    val positionMs: Long = 0
) {
    init { require(index in 0 until count && positionMs >= 0 && UUID.fromString(id).toString() == id) }

    constructor(record: DirectoryRecord) : this(record.id, record.origin, record.index,
        record.videos.size, record.videos[record.index].name, record.positionMs)

    companion object {
        const val LIMIT = 20

        fun merge(recent: List<HistoryEntry>, existing: List<HistoryEntry>): List<HistoryEntry> {
            val result = mutableListOf<HistoryEntry>()
            for (entry in recent + existing) {
                if (result.none { it.origin.sameDirectory(entry.origin) }) result += entry
                if (result.size == LIMIT) break
            }
            return result
        }

        fun encode(entries: List<HistoryEntry>, key: SecretKey): ByteArray {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { out ->
                out.writeByte(2)
                out.writeInt(entries.size)
                entries.forEach {
                    out.writeUTF(it.id)
                    it.origin.writeTo(out)
                    out.writeInt(it.index)
                    out.writeInt(it.count)
                    out.writeUTF(it.name)
                    out.writeLong(it.positionMs)
                }
            }
            return SealedBytes.encrypt(bytes.toByteArray(), "history-index", key)
        }

        fun decode(bytes: ByteArray, key: SecretKey): List<HistoryEntry> {
            val plain = SealedBytes.decrypt(bytes, "history-index", key)
            return DataInputStream(ByteArrayInputStream(plain)).use { input ->
                val version = input.readUnsignedByte().also { require(it in 1..2) }
                List(input.readInt().also { require(it in 0..LIMIT) }) {
                    HistoryEntry(input.readUTF(), DirectoryOrigin.readFrom(input),
                        input.readInt(), input.readInt(), input.readUTF(),
                        if (version >= 2) input.readLong() else 0L)
                }
            }
        }
    }
}

// mpv emits property updates while loading and seeking. Do not replace a bookmark
// with the temporary zero before playback has actually restarted.
internal class DirectoryProgress(val uri: String, val resumeMs: Long, private val save: (Long) -> Unit) {
    private var ready = false
    private var stored = resumeMs
    private var latest = resumeMs
    private var nextUpdate = 0L

    companion object {
        fun resumeTime(ms: Long, duration: Double?): Long =
            if (duration != null && duration > 0 && ms >= duration * 1000) 0L else ms
    }

    @Synchronized fun seeking() {
        // A seek can fail (e.g. the NAS went offline). Keep the last played time
        // until mpv confirms playback at the new position.
        ready = false
    }

    @Synchronized fun restart(now: Long) {
        ready = true
        // PLAYBACK_RESTART also fires after every seek and decoder change.
        if (nextUpdate == 0L) nextUpdate = now + 10_000
    }

    @Synchronized fun checkpoint(now: Long, force: Boolean, observedSeconds: Long? = null, read: () -> Double?) {
        if (!ready) return
        if (observedSeconds != null && observedSeconds >= 0) latest = observedSeconds * 1000
        if (!force && now < nextUpdate) return
        val seconds = read()?.takeIf { it.isFinite() && it >= 0 } ?: return
        nextUpdate = now + 10_000
        latest = (seconds * 1000).toLong()
        persist(latest)
    }

    private fun persist(ms: Long) {
        if (ms == stored) return
        stored = ms
        save(ms)
    }

    @Synchronized fun end(finished: Boolean) {
        ready = false
        // At END_FILE mpv no longer exposes time-pos. On an interrupted stream
        // use the last observed second, preserving a more precise pause/exit save.
        if (finished) persist(0)
        else if (kotlin.math.abs(latest - stored) >= 1000) persist(latest)
    }
}

internal object DirectoryHistory {
    private const val LIST = "00000000-0000-0000-0000-000000000001"
    private const val CURSOR = "00000000-0000-0000-0000-000000000002"
    private const val INDEX = "00000000-0000-0000-0000-000000000003"
    private const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
    private val worker = Executors.newSingleThreadExecutor()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private fun files(app: Context) = SecureFiles(app, "directory-history")
    private fun DirectoryOrigin.localTree() = takeIf { type == DirectoryType.LOCAL }?.let { Uri.parse(address) }

    private fun entries(files: SecureFiles): List<HistoryEntry> {
        val ids = files.ids()
        if (INDEX in ids) return files.read(INDEX, HistoryEntry::decode)
        if (LIST !in ids) return emptyList()
        // Migrate the old single playlist only after its most recent cursor is applied.
        val cursor = if (CURSOR !in ids) null else runCatching {
            files.read(CURSOR) { bytes, key -> SealedBytes.decrypt(bytes, "cursor", key).decodeToString() }
        }.getOrNull()
        val old = files.read(LIST, DirectoryRecord::decode).withCursor(cursor)
        val migrated = listOf(HistoryEntry(old))
        files.write(old.id, old::encode)
        files.write(INDEX) { HistoryEntry.encode(migrated, it) }
        files.delete(LIST)
        files.delete(CURSOR)
        return migrated
    }

    private fun load(files: SecureFiles, entry: HistoryEntry) =
        files.read(entry.id, DirectoryRecord::decode).copy(index = entry.index, positionMs = entry.positionMs)

    private fun <T> read(app: Context, done: (Result<T>) -> Unit, block: (SecureFiles) -> T) {
        worker.execute {
            val result = runCatching { block(files(app)) }
            main.post { done(result) }
        }
    }

    fun list(app: Context, done: (Result<List<HistoryEntry>>) -> Unit) = read(app, done, ::entries)

    fun open(app: Context, entry: HistoryEntry, done: (Result<DirectoryRecord>) -> Unit) =
        read(app, done) { files -> load(files, entries(files).first { it.id == entry.id }) }

    fun export(app: Context, done: (Result<List<DirectoryRecord>>) -> Unit) =
        read(app, done) { files -> entries(files).map { load(files, it) } }

    private fun release(app: Context, tree: Uri?) {
        if (tree != null) runCatching { app.contentResolver.releasePersistableUriPermission(tree, READ) }
    }

    // Publish the new index atomically before pruning any replaced files or grants.
    private fun commit(app: Context, files: SecureFiles, old: List<HistoryEntry>, next: List<HistoryEntry>) {
        files.write(INDEX) { HistoryEntry.encode(next, it) }
        val keep = next.map { it.id }.toSet() + INDEX
        files.ids().filterNot(keep::contains).forEach(files::delete)
        old.mapNotNull { it.origin.localTree() }.filter { uri ->
            next.none { it.origin.localTree() == uri }
        }.forEach { release(app, it) }
    }

    fun remove(app: Context, entry: HistoryEntry?, done: (Boolean) -> Unit) {
        worker.execute {
            val ok = runCatching {
                val files = files(app)
                if (entry == null) {
                    // Only offered for an unreadable index.
                    files.ids().forEach(files::delete)
                } else {
                    val old = entries(files)
                    commit(app, files, old, old.filterNot { it.id == entry.id })
                }
            }.isSuccess
            main.post { done(ok) }
        }
    }

    private fun insert(app: Context, records: List<DirectoryRecord>) {
        val files = files(app)
        val old = entries(files)
        val next = HistoryEntry.merge(records.map(::HistoryEntry), old)
        records.forEach { record -> files.write(record.id, record::encode) }
        commit(app, files, old, next)
    }

    fun restoreBackup(app: Context, records: List<DirectoryRecord>, done: (Boolean) -> Unit) {
        worker.execute {
            val ok = runCatching {
                insert(app, records.map { it.copy(id = UUID.randomUUID().toString()) })
            }.isSuccess
            main.post { done(ok) }
        }
    }

    fun save(app: Context, record: DirectoryRecord) {
        worker.execute {
            val tree = record.origin.localTree()
            var acquired = false
            runCatching {
                if (tree != null && app.contentResolver.persistedUriPermissions.none {
                        it.uri == tree && it.isReadPermission
                    }) {
                    app.contentResolver.takePersistableUriPermission(tree, READ)
                    acquired = true
                }
                insert(app, listOf(record))
            }.onFailure {
                if (acquired) release(app, tree)
                main.post { Toast.makeText(app, "无法保存此目录的播放历史，本次仍可播放", Toast.LENGTH_LONG).show() }
            }
        }
    }

    fun position(app: Context, id: String, index: Int, positionMs: Long, loadedName: String? = null) {
        worker.execute {
            runCatching {
                val files = files(app)
                val old = entries(files)
                val entry = old.find { it.id == id } ?: return@runCatching
                // Only FILE_LOADED may change episodes. A late progress event must not.
                if (index !in 0 until entry.count || (entry.index != index && loadedName == null))
                    return@runCatching
                val current = entry.copy(index = index, name = loadedName ?: entry.name, positionMs = positionMs)
                if (entry == current) return@runCatching
                val updated = old.map { if (it == entry) current else it }
                files.write(INDEX) { HistoryEntry.encode(updated, it) }
            }
        }
    }
}
