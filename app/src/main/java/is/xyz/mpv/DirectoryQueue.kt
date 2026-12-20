package `is`.xyz.mpv

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import `is`.xyz.mpv.net.Share
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal object VideoFiles {
    private val extensions = "mp4 m4v mkv webm avi mov flv wmv mpeg mpg ts m2ts mts 3gp 3g2 vob ogv mxf asf divx rm rmvb f4v m2v hevc h264 h265 av1".split(" ").toSet()
    fun accepts(name: String, type: String? = null) =
        type?.startsWith("video/", true) == true || name.substringAfterLast('.', "").lowercase() in extensions

    // Compare numeric runs without a fixed integer width (Episode 2 before Episode 10).
    private val numbers = Regex("[0-9]+")
    fun sortKey(path: String) = numbers.replace(path.lowercase()) {
        val digits = it.value.trimStart('0').ifEmpty { "0" }
        digits.length.toString().padStart(8, '0') + digits
    }

    fun label(name: String) = name.replace(Regex("[\\r\\n\\x00]"), " ")
}

internal object DirectoryQueue {
    const val ACTION = "dev.framegen.PLAY_DIRECTORY"
    class Video(val ref: VideoRef, val open: () -> ParcelFileDescriptor)
    class Scan(val origin: DirectoryOrigin, val restoredIndex: Int? = null) {
        val items = mutableListOf<Video>()
        var unreadable = 0
    }

    private fun localVideo(ctx: Context, tree: Uri, ref: VideoRef) = Video(ref) {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, ref.documentId)
        requireNotNull(ctx.contentResolver.openFileDescriptor(uri, "r"))
    }

    private fun networkVideo(ctx: Context, share: Share, root: List<String>, ref: VideoRef) = Video(ref) {
        RemotePlayback.descriptor(ctx, share, root + ref.name.split('/'))
    }

    fun local(ctx: Context, tree: Uri, check: () -> Unit): Scan {
        val root = DocumentsContract.getTreeDocumentId(tree)
        val title = runCatching {
            ctx.contentResolver.query(DocumentsContract.buildDocumentUriUsingTree(tree, root),
                arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: root.substringAfterLast('/').substringAfterLast(':').ifBlank { "本地目录" }
        val scan = Scan(DirectoryOrigin(DirectoryType.LOCAL, tree.toString(), title))
        val pending = ArrayDeque<Pair<String, String>>()
        val seen = mutableSetOf<String>()
        pending.add(root to "")
        val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        while (pending.isNotEmpty()) {
            check()
            val (id, prefix) = pending.removeFirst()
            if (!seen.add(id)) continue
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            try {
                requireNotNull(ctx.contentResolver.query(children, projection, null, null, null)).use { cursor ->
                    while (cursor.moveToNext()) {
                        check()
                        val child = cursor.getString(0) ?: continue
                        val name = cursor.getString(1) ?: continue
                        val type = cursor.getString(2)
                        if (type == Document.MIME_TYPE_DIR) {
                            pending.add(child to "$prefix$name/")
                        } else if (VideoFiles.accepts(name, type)) {
                            scan.items.add(localVideo(ctx, tree, VideoRef(prefix + name, child)))
                        }
                    }
                    // Some providers return a partial directory while they fetch more.
                    if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) scan.unreadable++
                }
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (_: Exception) {
                scan.unreadable++
            }
        }
        return scan
    }

    fun network(ctx: Context, share: Share, root: List<String>, check: () -> Unit): Scan {
        val scan = Scan(DirectoryOrigin.network(share, root))
        val pending = ArrayDeque<List<String>>()
        pending.add(root)
        share.open().use { source ->
            while (pending.isNotEmpty()) {
                check()
                val path = pending.removeFirst()
                val entries = try { source.list(path) } catch (_: Exception) {
                    scan.unreadable++
                    continue
                }
                for (entry in entries.distinctBy { it.name }) {
                    check()
                    val child = path + entry.name
                    if (entry.directory) {
                        // A WebDAV binding or SMB junction can lead back into an ancestor.
                        if (child.size - root.size <= 64) pending.add(child) else scan.unreadable++
                    } else if (VideoFiles.accepts(entry.name)) {
                        val ref = VideoRef(child.drop(root.size).joinToString("/"))
                        scan.items.add(networkVideo(ctx, share, root, ref))
                    }
                }
            }
        }
        return scan
    }

    fun restore(ctx: Context, record: DirectoryRecord, share: Share?, check: () -> Unit): Scan {
        val origin = record.origin
        val scan = Scan(origin, record.index)
        val tree = if (origin.type == DirectoryType.LOCAL) Uri.parse(origin.address) else null
        // Check the saved entry before handing the list to mpv. Otherwise an offline
        // server could cause a separate connection timeout for every episode.
        val current = record.videos[record.index]
        if (tree != null) {
            localVideo(ctx, tree, current).open().close()
        } else {
            requireNotNull(share).open().use { it.open(origin.path + current.name.split('/')).close() }
        }
        for (ref in record.videos) {
            check()
            scan.items.add(if (tree != null) localVideo(ctx, tree, ref)
                else networkVideo(ctx, requireNotNull(share), origin.path, ref))
        }
        return scan
    }

    // No credentials, large file lists or raw FDs in Intents. mpv opens entries
    // lazily through the registered read-only protocol, including after shuffle.
    private class Queue(val file: File, val entries: Map<String, Video>, val record: DirectoryRecord) {
        var saved = false
    }
    private val pending = ConcurrentHashMap<String, Queue>()
    private val active = ConcurrentHashMap<String, Queue>()

    fun prepare(ctx: Context, scan: Scan, previous: DirectoryRecord?, check: () -> Unit): String {
        // The mpv unload guard in ci/register_filter.py only applies to remote queues.
        val token = (if (scan.origin.type == DirectoryType.LOCAL) "" else "net-") + UUID.randomUUID()
        val entries = linkedMapOf<String, Video>()
        val sorted = if (scan.restoredIndex != null) scan.items
            else scan.items.sortedBy { VideoFiles.sortKey(it.ref.name) }
        val refs = sorted.map { it.ref }
        val start = scan.restoredIndex ?: DirectoryRecord.rescanIndex(refs, previous?.let { it.videos[it.index] })
        val resume = previous?.positionFor(refs[start]) ?: 0L
        val file = File.createTempFile("framegen-", ".m3u8", ctx.cacheDir)
        try {
            file.bufferedWriter().use { writer ->
                writer.appendLine("#EXTM3U")
                sorted.forEachIndexed { i, video ->
                    check()
                    val ext = video.ref.name.substringAfterLast('.', "").lowercase()
                        .takeIf { it.matches(Regex("[a-z0-9]{1,8}")) } ?: "video"
                    val uri = "fgvideo://$token/$i.$ext"
                    entries[uri] = video
                    writer.appendLine("#EXTINF:-1,${VideoFiles.label(video.ref.name)}")
                    writer.appendLine(uri)
                }
            }
            // Read the trusted generated list through the same protocol. mpv
            // intentionally disallows custom streams in arbitrary file playlists.
            entries["fgvideo://$token/playlist.m3u8"] = Video(VideoRef("playlist.m3u8")) {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            pending[token] = Queue(file, entries, DirectoryRecord(scan.origin, refs, start, positionMs = resume))
            Handler(Looper.getMainLooper()).postDelayed({ discard(token) }, 30000)
            return token
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    fun discard(token: String) { pending.remove(token)?.file?.delete() }

    fun launch(ctx: Context, token: String) {
        ctx.startActivity(Intent(ctx, MPVActivity::class.java).setAction(ACTION).putExtra("queue", token))
    }

    fun take(intent: Intent): String? {
        val token = intent.getStringExtra("queue") ?: return null
        val queue = pending.remove(token) ?: return null
        active[token] = queue
        return "fgvideo://$token/playlist.m3u8"
    }

    fun open(uri: String): Int {
        val token = uri.removePrefix("fgvideo://").substringBefore('/')
        val video = active[token]?.entries?.get(uri) ?: return -1
        return runCatching { video.open().use { it.detachFd() } }.getOrDefault(-1)
    }

    fun load(uri: String) {
        val queue = active[uri.removePrefix("fgvideo://").substringBefore('/')] ?: return
        val previous = MPVLib.getPropertyString("playlist-start") ?: "auto"
        MPVLib.setPropertyString("playlist-start", queue.record.index.toString())
        try {
            MPVLib.command(arrayOf("loadlist", uri))
        } finally {
            MPVLib.setPropertyString("playlist-start", previous)
        }
    }

    // Record successful playback, not stream opens (mpv can prefetch the next episode).
    fun fileLoaded(app: Context, uri: String, duration: Double?): DirectoryProgress? {
        val queue = active[uri.removePrefix("fgvideo://").substringBefore('/')] ?: return null
        if (uri !in queue.entries) return null
        val index = uri.substringAfterLast('/').substringBefore('.').toIntOrNull() ?: return null
        val record = queue.record
        val resume = if (!queue.saved && index == record.index)
            DirectoryProgress.resumeTime(record.positionMs, duration) else 0L
        if (!queue.saved) {
            queue.saved = true
            DirectoryHistory.save(app, record.copy(index = index, positionMs = resume))
        } else {
            DirectoryHistory.position(app, record.id, index, 0, record.videos[index].name)
        }
        return DirectoryProgress(uri, resume) { ms -> DirectoryHistory.position(app, record.id, index, ms) }
    }

    fun clear() {
        active.values.forEach { it.file.delete() }
        active.clear()
    }
}
