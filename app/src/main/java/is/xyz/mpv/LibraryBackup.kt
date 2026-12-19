package `is`.xyz.mpv

import `is`.xyz.mpv.net.FavoriteCodec
import `is`.xyz.mpv.net.NetworkSource
import `is`.xyz.mpv.net.RemoteAddress
import `is`.xyz.mpv.net.SealedBytes
import `is`.xyz.mpv.net.Share
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Portable archive. Keystore keys and Android URI grants never leave the device. */
internal class LibraryBackup(val favorites: List<Share>, val history: List<DirectoryRecord>) {
    init {
        require(favorites.size <= 4096 && favorites.map { it.id }.distinct().size == favorites.size)
        for (share in favorites) {
            require(UUID.fromString(share.id).toString() == share.id)
            validateRemote(share.smb, share.url, share.path)
        }
        require(history.size <= HistoryEntry.LIMIT)
        history.forEach { record ->
            val origin = record.origin
            if (origin.type == DirectoryType.LOCAL) {
                require(origin.address.startsWith("content://") && record.videos.all { it.documentId.isNotEmpty() })
            } else {
                validateRemote(origin.type == DirectoryType.SMB, origin.address, origin.path)
                require(record.videos.all { it.name.split('/').all(NetworkSource::safeName) })
            }
        }
    }

    fun encode(password: CharArray): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(favorites.size)
            favorites.forEach {
                out.writeUTF(it.id)
                FavoriteCodec.writeTo(out, it)
            }
            out.writeInt(history.size)
            history.forEach { it.writeTo(out) }
        }
        require(bytes.size() <= MAX_SIZE - magic.size - SALT_SIZE - 28)
        val salt = ByteArray(SALT_SIZE).also { SecureRandom().nextBytes(it) }
        return magic + salt + SealedBytes.encrypt(bytes.toByteArray(), VERSION, key(password, salt))
    }

    companion object {
        private const val MAX_SIZE = 16 * 1024 * 1024
        private const val SALT_SIZE = 16
        private const val LEGACY = "FrameGenBackup-v1"
        private const val VERSION = "FrameGenBackup-v2"
        private val magic = VERSION.toByteArray()

        private fun validateRemote(smb: Boolean, url: String, path: List<String>) {
            require(path.all(NetworkSource::safeName))
            if (smb) RemoteAddress.splitSmb(url) else {
                require("://" in url)
                RemoteAddress.dav(url)
            }
        }

        private fun key(password: CharArray, salt: ByteArray): SecretKeySpec {
            val spec = PBEKeySpec(password, salt, 600_000, 256)
            try {
                val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
            } finally {
                spec.clearPassword()
            }
        }

        fun decode(stream: InputStream, password: CharArray): LibraryBackup {
            val source = DataInputStream(stream)
            val version = ByteArray(magic.size).also { source.readFully(it) }.decodeToString()
            require(version == VERSION || version == LEGACY)
            val salt = ByteArray(SALT_SIZE).also { source.readFully(it) }
            val encrypted = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = source.read(buffer)
                if (count < 0) break
                require(encrypted.size() + count <= MAX_SIZE - magic.size - SALT_SIZE)
                encrypted.write(buffer, 0, count)
            }
            val plain = SealedBytes.decrypt(encrypted.toByteArray(), version, key(password, salt))
            return DataInputStream(ByteArrayInputStream(plain)).use { input ->
                val count = input.readInt()
                require(count in 0..4096)
                val shares = List(count) { FavoriteCodec.readFrom(input, input.readUTF()) }
                val size = if (version == LEGACY) input.readUnsignedByte() else input.readInt()
                require(size in 0..HistoryEntry.LIMIT)
                val history = List(size) { DirectoryRecord.readFrom(input) }
                require(input.available() == 0)
                LibraryBackup(shares, history)
            }
        }
    }
}
