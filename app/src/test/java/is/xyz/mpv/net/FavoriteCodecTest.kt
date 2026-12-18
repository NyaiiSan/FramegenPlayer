package `is`.xyz.mpv.net

import org.junit.Assert.*
import org.junit.Test
import java.security.GeneralSecurityException
import java.util.UUID
import javax.crypto.KeyGenerator

class FavoriteCodecTest {
    private fun key() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test fun favoriteRoundTrip() {
        val key = key()
        for (s in listOf(
            Share(true, "smb://nas/共享", "HOME\\用户", "p@ss 雪", "电影", path = listOf("动作", "2026")),
            Share(false, "https://nas/dav/", "", "", "WebDAV"),
            Share(false, "http://192.168.1.4/dav/", "user", "pw", allowLanHttp = true)
        )) {
            val bytes = FavoriteCodec.encode(s, key)
            assertFalse(bytes.contentEquals(FavoriteCodec.encode(s, key)))
            assertFalse(bytes.decodeToString().contains(s.url))
            val restored = FavoriteCodec.decode(bytes, s.id, key)
            assertEquals(s.smb, restored.smb)
            assertEquals(s.url, restored.url)
            assertEquals(s.user, restored.user)
            assertEquals(s.password, restored.password)
            assertEquals(s.path, restored.path)
            assertEquals(s.name, restored.name)
            assertEquals(s.id, restored.id)
            assertEquals(s.allowLanHttp, restored.allowLanHttp)
        }
    }

    @Test fun rejectChangedEntry() {
        val s = Share(true, "smb://nas/Movies", "user", "secret")
        val key = key()
        val bytes = FavoriteCodec.encode(s, key)
        assertThrows(GeneralSecurityException::class.java) {
            FavoriteCodec.decode(bytes, UUID.randomUUID().toString(), key)
        }
        assertThrows(GeneralSecurityException::class.java) { FavoriteCodec.decode(bytes, s.id, key()) }
        bytes[12] = (bytes[12].toInt() xor 1).toByte()
        assertThrows(GeneralSecurityException::class.java) { FavoriteCodec.decode(bytes, s.id, key) }
    }
}
