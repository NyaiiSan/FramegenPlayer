package `is`.xyz.mpv.net

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object FavoriteCodec {
    private const val VERSION = 2

    fun encode(share: Share, key: SecretKey): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeByte(VERSION)
            out.writeBoolean(share.smb)
            for (s in listOf(share.url, share.user, share.password, share.name)) out.writeUTF(s)
            out.writeInt(share.path.size)
            share.path.forEach(out::writeUTF)
            out.writeBoolean(share.allowLanHttp)
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(share.id.toByteArray())
        check(cipher.iv.size == 12)
        return cipher.iv + cipher.doFinal(buffer.toByteArray())
    }

    fun decode(bytes: ByteArray, id: String, key: SecretKey): Share {
        require(bytes.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(id.toByteArray())
        val plain = cipher.doFinal(bytes, 12, bytes.size - 12)
        return DataInputStream(ByteArrayInputStream(plain)).use { input ->
            val version = input.readUnsignedByte()
            check(version in 1..VERSION)
            Share(input.readBoolean(), input.readUTF(), input.readUTF(), input.readUTF(),
                input.readUTF(), id, List(input.readInt()) { input.readUTF() }, version >= 2 && input.readBoolean())
        }
    }
}
