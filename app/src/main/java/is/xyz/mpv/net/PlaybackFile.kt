package `is`.xyz.mpv.net

import java.io.IOException
import java.io.InterruptedIOException

/** Owned by one proxy descriptor. Reads and close run serially on its worker. */
internal class PlaybackFile(
    path: List<String>,
    private val connect: () -> NetworkSource,
    private val onRetry: (offset: Long, attempt: Int, error: Exception) -> Unit = { _, _, _ -> },
    private val waitBeforeRetry: (Long) -> Unit = { Thread.sleep(it) },
) : NetworkSource.RemoteFile {
    private val path = path.toList()
    private class Session(val source: NetworkSource, val file: NetworkSource.RemoteFile) {
        fun close() {
            runCatching { file.close() }
            runCatching { source.close() }
        }
    }

    private fun open(): Session {
        val source = connect()
        try {
            return Session(source, source.open(path))
        } catch (e: Exception) {
            runCatching { source.close() }
            throw e
        }
    }

    private var session: Session? = open()
    private val size = session!!.file.length()
    private val version = session!!.file.revision()
    private var closed = false

    override fun length() = size

    override fun read(offset: Long, dest: ByteArray, start: Int, count: Int): Int {
        if (closed) throw IOException("网络文件已关闭")
        if (offset >= size || count == 0) return 0
        val wanted = minOf(count.toLong(), size - offset).toInt()
        var attempt = 0
        while (true) {
            try {
                val current = session ?: open().also { session = it }
                val file = current.file
                if (size != file.length() || (version != null && version != file.revision()))
                    throw NetworkSource.PermanentFailure("远程文件已变化")
                // A failed WebDAV body may already have overwritten part of the buffer.
                // Always refill the same range. Window publishes it only after success.
                val read = file.read(offset, dest, start, wanted)
                if (read <= 0) throw IOException("远程文件提前结束")
                return read
            } catch (e: Exception) {
                session?.close()
                session = null
                if (e is NetworkSource.PermanentFailure || attempt >= 2 ||
                    Thread.currentThread().isInterrupted) {
                    closed = true // mpv can probe a failed stream repeatedly
                    throw e
                }
                onRetry(offset, ++attempt, e)
                try {
                    waitBeforeRetry(if (attempt == 1) 250L else 750L)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    close()
                    throw InterruptedIOException()
                }
            }
        }
    }

    override fun close() {
        closed = true
        session?.close()
        session = null
    }
}
