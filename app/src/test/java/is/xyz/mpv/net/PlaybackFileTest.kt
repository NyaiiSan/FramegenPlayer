package `is`.xyz.mpv.net

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PlaybackFileTest {
    private val path = listOf("season", "01.mkv")
    private val base = (1L shl 33) + 7

    private inner class Source(
        var size: Long = base + 8, var tag: String = "v1",
        val readBlock: (Long, ByteArray, Int, Int) -> Int,
    ) : NetworkSource {
        var closed = 0
        var fileClosed = 0
        override fun list(path: List<String>) = emptyList<NetworkSource.Entry>()
        override fun open(path: List<String>): NetworkSource.RemoteFile {
            assertEquals(this@PlaybackFileTest.path, path)
            return object : NetworkSource.RemoteFile {
                override fun length() = size
                override fun revision() = tag
                override fun read(offset: Long, dest: ByteArray, start: Int, count: Int) =
                    readBlock(offset, dest, start, count)
                override fun close() { fileClosed++ }
            }
        }
        override fun close() { closed++ }
    }

    @Test fun reconnectsAtMissingRangeAfterShortReadAndFailedOpen() {
        val first = Source { pos, out, _, _ ->
            if (pos != base) throw IllegalStateException("SMB session disconnected")
            out[0] = 10
            out[1] = 11
            2
        }
        val second = Source { pos, out, _, count ->
            assertEquals(base + 2, pos)
            repeat(count) { out[it] = (12 + it).toByte() }
            count
        }
        var opens = 0
        val delays = mutableListOf<Long>()
        PlaybackFile(path, {
            when (++opens) {
                1 -> first
                2 -> throw IOException("offline")
                else -> second
            }
        }, waitBeforeRetry = { delays.add(it) }).use {
            val window = NetworkSource.Window(it)
            val data = ByteArray(8)
            assertEquals(8, window.read(base, 8, data))
            assertArrayEquals(byteArrayOf(10,11,12,13,14,15,16,17), data)
            assertEquals(0, window.read(base + 8, 8, data))
            assertEquals(3, opens)
            assertEquals(listOf(250L, 750L), delays)
        }
        for (source in listOf(first, second)) {
            assertEquals(1, source.closed)
            assertEquals(1, source.fileClosed)
        }
    }

    @Test fun prematureEofIsBoundedAndNeverReportedAsEnd() {
        val sessions = mutableListOf<Source>()
        PlaybackFile(path, {
            Source { _, _, _, _ -> if (sessions.size == 1) 0 else -1 }.also { sessions.add(it) }
        }, waitBeforeRetry = {}).use {
            val window = NetworkSource.Window(it)
            repeat(4) { assertThrows(IOException::class.java) { window.read(base, 1, ByteArray(1)) } }
        }
        assertEquals(3, sessions.size)
        assertTrue(sessions.all { it.closed == 1 && it.fileClosed == 1 })
    }

    @Test fun refusesChangedSizeOrRevisionBeforeReadingReplacement() {
        for (changeSize in listOf(true, false)) {
            val first = Source { _, _, _, _ -> throw IOException() }
            val replacement = Source { _, _, _, _ -> error("must not read") }
            if (changeSize) replacement.size++ else replacement.tag = "v2"
            var opens = 0
            PlaybackFile(path, { if (++opens == 1) first else replacement }, waitBeforeRetry = {}).use {
                assertThrows(NetworkSource.PermanentFailure::class.java) {
                    it.read(base, ByteArray(4), 0, 4)
                }
            }
            assertEquals(2, opens)
            assertEquals(1, replacement.closed)
        }
    }

    @Test fun webDavRestartsTruncatedResponseAtOriginalSeekOffset() {
        fun range(bytes: String, body: String) = MockResponse().setResponseCode(206)
            .setHeader("Content-Range", "bytes $bytes/8").setHeader("ETag", "\"v1\"").setBody(body)
        MockWebServer().use { server ->
            server.enqueue(range("0-0", "a"))
            server.enqueue(range("4-7", "xx"))
            server.enqueue(range("0-0", "a"))
            server.enqueue(range("4-7", "efgh"))
            server.enqueue(MockResponse().setResponseCode(403))
            val root = server.url("/dav/").toString()
            PlaybackFile(path, { WebDavSource(root, "", "") }, waitBeforeRetry = {}).use {
                val window = NetworkSource.Window(it)
                val data = ByteArray(4)
                assertEquals(4, window.read(4, 4, data))
                assertEquals("efgh", String(data, Charsets.UTF_8))
                assertThrows(NetworkSource.PermanentFailure::class.java) { window.read(1, 2, data) }
            }
            assertEquals(5, server.requestCount)
            for (range in listOf("0-0", "4-7", "0-0", "4-7", "1-7")) {
                val req = server.takeRequest()
                assertEquals("/dav/season/01.mkv", req.path)
                assertEquals("bytes=$range", req.getHeader("Range"))
            }
        }
    }
}
