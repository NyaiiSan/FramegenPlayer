package `is`.xyz.mpv

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import `is`.xyz.mpv.net.NetworkSource
import java.util.UUID

/** A one-use capability keeps credentials, paths and raw descriptors out of Intents. */
internal object RemotePlayback {
    const val ACTION = "dev.framegen.OPEN_REMOTE"
    private val pending = mutableMapOf<String, ParcelFileDescriptor>()

    // Called from the connection worker. The last close of this descriptor ends the session.
    fun descriptor(context: Context, source: NetworkSource, file: NetworkSource.RemoteFile): ParcelFileDescriptor {
        val thread = HandlerThread("FrameGen-Read").apply { start() }
        val window = NetworkSource.Window(file)
        val callback = object : ProxyFileDescriptorCallback() {
            override fun onGetSize() = file.length()
            override fun onRead(offset: Long, size: Int, data: ByteArray): Int =
                try {
                    window.read(offset, size, data)
                } catch (e: Exception) {
                    throw ErrnoException("remote read", OsConstants.EIO, e)
                }

            override fun onRelease() {
                runCatching { file.close() }
                runCatching { source.close() }
                thread.quitSafely()
            }
        }
        try {
            return requireNotNull(context.getSystemService(StorageManager::class.java))
                .openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, Handler(thread.looper))
        } catch (e: Exception) {
            callback.onRelease()
            throw e
        }
    }

    // Registration and consumption are both confined to the main thread.
    fun launch(context: Context, fd: ParcelFileDescriptor) {
        val token = UUID.randomUUID().toString()
        pending[token] = fd
        Handler(Looper.getMainLooper()).postDelayed({ pending.remove(token)?.close() }, 30_000)
        context.startActivity(Intent(context, MPVActivity::class.java)
            .setAction(ACTION).putExtra("stream", token))
    }

    fun take(intent: Intent): ParcelFileDescriptor? =
        intent.getStringExtra("stream")?.let { pending.remove(it) }
}
