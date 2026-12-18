package `is`.xyz.mpv.net

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

internal class Share(
    val smb: Boolean, val url: String, val user: String, val password: String,
    val name: String = "", val id: String = UUID.randomUUID().toString(),
    val path: List<String> = emptyList(), val allowLanHttp: Boolean = false
) {
    val title get() = name.ifBlank { path.lastOrNull() ?: url.substringAfter("://").trimEnd('/') }
    fun open(): NetworkSource = if (smb) SmbSource(url.replace(" ", "%20"), user, password)
        else WebDavSource(url, user, password, allowLanHttp)
}

// One authenticated, atomic file per favorite. A damaged entry can be deleted
// independently. Even the label and path stay out of SharedPreferences.
internal class Favorites(context: Context) {
    private val files = SecureFiles(context, "favorites")
    fun ids() = files.ids()
    fun delete(id: String) = files.delete(id)
    fun save(share: Share) = files.write(share.id) { FavoriteCodec.encode(share, it) }
    fun read(id: String) = files.read(id) { bytes, key -> FavoriteCodec.decode(bytes, id, key) }
}

internal class SecureFiles(context: Context, name: String) {
    private val folder = File(context.noBackupFilesDir, name)
    private val alias = "framegen.$name.v1"
    private fun file(id: String) = AtomicFile(File(folder, UUID.fromString(id).toString()))
    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return generator.generateKey()
    }

    fun write(id: String, encode: (SecretKey) -> ByteArray) {
        check(folder.isDirectory || folder.mkdirs())
        val bytes = encode(key(true))
        val target = file(id)
        val stream = target.startWrite()
        try {
            stream.write(bytes)
            target.finishWrite(stream)
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
    }

    fun ids() = folder.list().orEmpty().filter { runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) }
    fun delete(id: String) = file(id).delete()

    fun <T> read(id: String, decode: (ByteArray, SecretKey) -> T) = decode(file(id).readFully(), key(false))
}
