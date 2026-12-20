package `is`.xyz.mpv

import `is`.xyz.mpv.net.Share
import `is`.xyz.mpv.net.SealedBytes
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator
import org.junit.Assert.*
import org.junit.Test

class DirectoryHistoryTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val episodes = listOf(VideoRef("第一季/第2集.mkv", "a:2"), VideoRef("第二季/第10集.mp4", "b:10"))
    private val local = DirectoryRecord(
        DirectoryOrigin(DirectoryType.LOCAL, "content://provider/tree/abc", "我的剧集"), episodes, 1)

    @Test fun oldIndexAndPlaylistWithoutTimeDefaultToZero() {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(1)
            out.writeInt(1)
            out.writeUTF(local.id)
            local.origin.writeTo(out)
            out.writeInt(1)
            out.writeInt(2)
            out.writeUTF(episodes[1].name)
        }
        val index = SealedBytes.encrypt(bytes.toByteArray(), "history-index", key)
        assertEquals(HistoryEntry(local), HistoryEntry.decode(index, key).single())
        bytes.reset()
        DataOutputStream(bytes).use { out ->
            out.writeByte(1)
            out.writeUTF(local.id)
            out.writeInt(1)
            local.origin.writeTo(out)
            out.writeInt(2)
            episodes.forEach { out.writeUTF(it.name); out.writeUTF(it.documentId) }
        }
        assertEquals(local, DirectoryRecord.readFrom(DataInputStream(ByteArrayInputStream(bytes.toByteArray()))))
    }

    @Test fun resumeOnlyAppliesToTheMatchingEpisode() {
        val record = local.copy(positionMs = 123_456)
        val entries = listOf(HistoryEntry(record))
        assertEquals(entries, HistoryEntry.decode(HistoryEntry.encode(entries, key), key))
        assertEquals(record, DirectoryRecord.decode(record.encode(key), key))
        assertEquals(123_456L, record.positionFor(episodes[1].copy(name = "renamed")))
        assertEquals(0L, record.positionFor(episodes[0]))
        assertEquals(0L, DirectoryProgress.resumeTime(123_456, 90.0))
        assertEquals(123_456L, DirectoryProgress.resumeTime(123_456, 720.0))
    }

    @Test fun checkpointsIgnoreStartupZeroAndSaveExactExitUnlessFinished() {
        val saved = mutableListOf<Long>()
        val progress = DirectoryProgress("video", 123_456) { saved.add(it) }
        progress.checkpoint(0, true) { 0.0 }
        progress.restart(500)
        progress.checkpoint(800, false) { 123.5 }
        assertTrue(saved.isEmpty())
        progress.checkpoint(10_501, false) { 133.5 }
        progress.checkpoint(10_600, true) { 88.125 }
        progress.end(false)
        progress.checkpoint(10_700, true) { 0.0 }
        assertEquals(listOf(133_500L, 88_125L), saved)
        DirectoryProgress("video", 88_125) { saved.add(it) }.end(true)
        assertEquals(0L, saved.last())
    }

    @Test fun repeatedSeeksDoNotPostponePeriodicSavesOrSaveUnplayedTargets() {
        val saved = mutableListOf<Long>()
        val progress = DirectoryProgress("video", 0) { saved.add(it) }
        progress.restart(0)
        for (n in 1L..3L) {
            progress.seeking()
            progress.checkpoint(n * 3000, true, 400L) { error("pending seek") }
            progress.restart(n * 3000 + 100)
        }
        progress.checkpoint(10_001, false, 53L) { 53.25 }
        assertEquals(listOf(53_250L), saved)
        progress.checkpoint(12_000, false, 55L) { error("too early for another write") }
        progress.seeking()
        progress.checkpoint(12_100, false, 400L) { error("failed seek") }
        progress.end(false)
        assertEquals(listOf(53_250L, 55_000L), saved)
    }

    @Test fun interruptionPreservesExactExitAndNaturalEofClearsLastObservation() {
        val saved = mutableListOf<Long>()
        val progress = DirectoryProgress("video", 0) { saved.add(it) }
        progress.restart(0)
        progress.checkpoint(3000, true) { 18.625 }
        progress.checkpoint(3100, false, 19L) { error("already saved") }
        progress.end(false)
        assertEquals(listOf(18_625L), saved)
        val last = DirectoryProgress("video", 18_625) { saved.add(it) }
        last.restart(4000)
        last.checkpoint(5000, false, 20L) { error("not due yet") }
        last.end(true)
        assertEquals(listOf(18_625L, 0L), saved)
    }

    @Test fun localSnapshotSurvivesRestartAndKeepsDocumentIds() {
        val bytes = local.encode(key)
        assertFalse(bytes.decodeToString().contains(local.origin.address))
        assertFalse(bytes.decodeToString().contains(episodes[0].name))
        assertEquals(local, DirectoryRecord.decode(bytes, key))
        bytes[15] = (bytes[15].toInt() xor 1).toByte()
        assertThrows(GeneralSecurityException::class.java) { DirectoryRecord.decode(bytes, key) }
    }

    @Test fun browsingAfterSavingUsesTheClosestFavoriteForHistory() {
        val folder = Share(true, "smb://nas/media", "alice", "pw", path = listOf("Shows"))
        val child = Share(true, folder.url, "alice", "pw", path = folder.path + "Series")
        val saved = mapOf(folder.path to folder, child.path to child)
        val season = child.path + "Season 1"
        val origin = DirectoryOrigin.network(requireNotNull(saved.favoriteFor(season)), season)
        assertTrue(origin.matches(child))
        assertFalse(origin.matches(folder))
        assertSame(child, saved.favoriteFor(child.path))
        assertSame(folder, saved.favoriteFor(folder.path + "Other"))
        assertNull(saved.favoriteFor(listOf("Shows2")))
        assertNull(saved.favoriteFor(emptyList()))
    }

    @Test fun networkHistoryReferencesTheCorrectFavoriteWithoutCredentials() {
        for (smb in listOf(true, false)) {
            val url = if (smb) "smb://NAS/视频" else "https://nas/dav/"
            val share = Share(smb, url, "alice", "password")
            val source = DirectoryOrigin.network(share, listOf("家庭", "电视剧"))
            val record = DirectoryRecord(source, episodes.map { VideoRef(it.name) })
            val restored = DirectoryRecord.decode(record.encode(key), key)
            assertEquals(record, restored)
            assertTrue(restored.origin.login)
            assertFalse(restored.origin.toString().contains("alice"))
            assertFalse(restored.origin.toString().contains("password"))
            assertTrue(restored.origin.matches(Share(smb, url, "alice", "new password", id = share.id)))
            assertFalse(restored.origin.matches(Share(smb, "$url/other", "", "", id = share.id)))
            assertFalse(restored.origin.matches(Share(smb, url, "", "")))
        }
    }

    @Test fun episodeCursorOnlyAppliesToItsOwnList() {
        val cursor = "${local.id}:0"
        assertEquals(0, local.withCursor(cursor).index)
        for (bad in listOf(null, "other:0", "${local.id}:-1", "${local.id}:2", "invalid")) {
            assertEquals(1, local.withCursor(bad).index)
        }
        assertEquals(1, DirectoryRecord(local.origin, episodes, 1).withCursor(cursor).index)
    }

    @Test fun rescanMatchesDocumentOrRelativeNetworkPathInsteadOfOldPosition() {
        val renamed = listOf(VideoRef("new.mkv", "new"), episodes[0], VideoRef("renamed.mp4", "b:10"))
        assertEquals(2, DirectoryRecord.rescanIndex(renamed, episodes[1]))
        val remote = listOf(VideoRef("S1/01.mp4"), VideoRef("S2/01.mp4"))
        assertEquals(1, DirectoryRecord.rescanIndex(remote, VideoRef("S2/01.mp4")))
        assertEquals(0, DirectoryRecord.rescanIndex(remote, VideoRef("removed.mp4")))
        assertEquals(0, DirectoryRecord.rescanIndex(remote, null))
    }

    @Test fun recentDirectoriesMoveToFrontAndEvictOnlyOldest() {
        val entries = (1..21).map {
            HistoryEntry(DirectoryRecord(local.origin.copy(address = "content://provider/tree/$it"), episodes, 1))
        }
        val full = HistoryEntry.merge(entries.take(20), emptyList())
        val added = HistoryEntry.merge(listOf(entries.last()), full)
        assertEquals(20, added.size)
        assertEquals(entries.last(), added.first())
        assertFalse(entries[19] in added)
        val replayed = HistoryEntry(DirectoryRecord(entries[5].origin.copy(title = "重命名"), episodes, 0))
        val reordered = HistoryEntry.merge(listOf(replayed), added)
        assertEquals(listOf(replayed) + added.filterNot { it == entries[5] }, reordered)
        assertEquals(0, reordered.first().index)
        assertEquals(1, reordered[1].index)
    }

    @Test fun encryptedIndexSeparatesRemotePathsAndRetainsEachPosition() {
        val share = Share(false, "https://nas/dav/", "alice", "secret")
        fun remote(path: String, index: Int) = HistoryEntry(DirectoryRecord(
            DirectoryOrigin.network(share, listOf("剧集", path)), episodes, index))
        val a = remote("A", 0)
        val b = remote("B", 1)
        val newer = remote("A", 1)
        val merged = HistoryEntry.merge(listOf(newer), listOf(b, a, HistoryEntry(local)))
        assertEquals(listOf(newer, b, HistoryEntry(local)), merged)
        val bytes = HistoryEntry.encode(merged, key)
        assertFalse(bytes.decodeToString().contains(share.url))
        assertEquals(merged, HistoryEntry.decode(bytes, key))
        bytes[20] = (bytes[20].toInt() xor 1).toByte()
        assertThrows(GeneralSecurityException::class.java) { HistoryEntry.decode(bytes, key) }
    }
}
