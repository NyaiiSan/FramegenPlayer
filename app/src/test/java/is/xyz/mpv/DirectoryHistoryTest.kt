package `is`.xyz.mpv

import `is`.xyz.mpv.net.Share
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator
import org.junit.Assert.*
import org.junit.Test

class DirectoryHistoryTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val episodes = listOf(VideoRef("第一季/第2集.mkv", "a:2"), VideoRef("第二季/第10集.mp4", "b:10"))
    private val local = DirectoryRecord(
        DirectoryOrigin(DirectoryType.LOCAL, "content://provider/tree/abc", "我的剧集"), episodes, 1)

    @Test fun localSnapshotSurvivesRestartAndKeepsDocumentIds() {
        val bytes = local.encode(key)
        assertFalse(bytes.decodeToString().contains(local.origin.address))
        assertFalse(bytes.decodeToString().contains(episodes[0].name))
        assertEquals(local, DirectoryRecord.decode(bytes, key))
        bytes[15] = (bytes[15].toInt() xor 1).toByte()
        assertThrows(GeneralSecurityException::class.java) { DirectoryRecord.decode(bytes, key) }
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
