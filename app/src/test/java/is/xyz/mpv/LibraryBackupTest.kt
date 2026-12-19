package `is`.xyz.mpv

import `is`.xyz.mpv.net.Share
import org.junit.Assert.*
import org.junit.Test
import java.security.GeneralSecurityException

class LibraryBackupTest {
    private val password = "独立 backup password".toCharArray()
    private val smb = Share(true, "smb://nas/电影", "HOME\\alice", "secret-value", "影视", path = listOf("2026"))
    private val dav = Share(false, "http://nas:8080/dav/", "alice", "web-secret", allowLanHttp = true)
    private val history = DirectoryRecord(DirectoryOrigin.network(smb, smb.path),
        listOf(VideoRef("第一季/01.mp4"), VideoRef("第一季/02.mp4")), 1)

    @Test fun archivePreservesCredentialsReferencesAndPositionWithoutDeviceKeys() {
        val data = LibraryBackup(listOf(smb, dav), history)
        val archive = data.encode(password)
        assertFalse(archive.contentEquals(data.encode(password)))
        assertFalse(archive.decodeToString().contains(smb.password))
        assertFalse(archive.decodeToString().contains(dav.url))
        val copy = LibraryBackup.decode(archive.inputStream(), password)
        assertEquals(history, copy.history)
        assertTrue(history.origin.matches(copy.favorites.first()))
        assertEquals(smb.path, copy.favorites.first().path)
        assertEquals(smb.password, copy.favorites.first().password)
        assertTrue(copy.favorites.last().allowLanHttp)
    }

    @Test fun rejectWrongPasswordAndCorruptionBeforeRestore() {
        val bytes = LibraryBackup(listOf(smb), null).encode(password)
        assertThrows(GeneralSecurityException::class.java) {
            LibraryBackup.decode(bytes.inputStream(), "incorrect".toCharArray())
        }
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        assertThrows(GeneralSecurityException::class.java) { LibraryBackup.decode(bytes.inputStream(), password) }
        assertThrows(Exception::class.java) { LibraryBackup.decode(bytes.take(9).toByteArray().inputStream(), password) }
    }

    @Test fun localHistoryCanBeRestoredWithoutFavorites() {
        val record = DirectoryRecord(DirectoryOrigin(DirectoryType.LOCAL, "content://provider/tree/123", "本地"),
            listOf(VideoRef("a.mp4", "tree:987")))
        val archive = LibraryBackup(emptyList(), record).encode(password)
        assertEquals(record, LibraryBackup.decode(archive.inputStream(), password).history)
    }

    @Test fun rejectDuplicateIdsAndInvalidNetworkPaths() {
        assertThrows(IllegalArgumentException::class.java) { LibraryBackup(listOf(dav, dav), null) }
        assertThrows(IllegalArgumentException::class.java) {
            LibraryBackup(listOf(smb), history.copy(videos = listOf(VideoRef("../escape")), index = 0))
        }
    }
}
