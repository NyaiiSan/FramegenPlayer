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
        val recent = listOf(history.copy(positionMs = 523_987),
            history.copy(origin = DirectoryOrigin.network(dav, listOf("电影")), positionMs = 130_123))
        val data = LibraryBackup(listOf(smb, dav), recent)
        val archive = data.encode(password)
        assertFalse(archive.contentEquals(data.encode(password)))
        assertFalse(archive.decodeToString().contains(smb.password))
        assertFalse(archive.decodeToString().contains(dav.url))
        val copy = LibraryBackup.decode(archive.inputStream(), password)
        assertEquals(recent, copy.history)
        assertTrue(history.origin.matches(copy.favorites.first()))
        assertEquals(smb.path, copy.favorites.first().path)
        assertEquals(smb.password, copy.favorites.first().password)
        assertTrue(copy.favorites.last().allowLanHttp)
    }

    @Test fun rejectWrongPasswordAndCorruptionBeforeRestore() {
        val bytes = LibraryBackup(listOf(smb), emptyList()).encode(password)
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
        val archive = LibraryBackup(emptyList(), listOf(record)).encode(password)
        assertEquals(listOf(record), LibraryBackup.decode(archive.inputStream(), password).history)
    }

    @Test fun rejectDuplicateIdsAndInvalidNetworkPaths() {
        assertThrows(IllegalArgumentException::class.java) { LibraryBackup(listOf(dav, dav), emptyList()) }
        assertThrows(IllegalArgumentException::class.java) {
            LibraryBackup(listOf(smb), listOf(history.copy(videos = listOf(VideoRef("../escape")), index = 0)))
        }
    }

    @Test fun legacyArchiveWithSinglePlaylistRemainsReadable() {
        val version = "FrameGenBackup-v1"
        val salt = ByteArray(16) { it.toByte() }
        val spec = javax.crypto.spec.PBEKeySpec(password, salt, 600_000, 256)
        val derived = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec)
        val key = javax.crypto.spec.SecretKeySpec(derived.encoded, "AES")
        val payload = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(payload).use {
            it.writeInt(0)
            it.writeBoolean(true)
            history.writeTo(it)
        }
        val bytes = version.toByteArray() + salt +
            `is`.xyz.mpv.net.SealedBytes.encrypt(payload.toByteArray(), version, key)
        assertEquals(listOf(history), LibraryBackup.decode(bytes.inputStream(), password).history)
    }
}
