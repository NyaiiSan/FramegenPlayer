package `is`.xyz.mpv

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import androidx.preference.PreferenceManager
import java.io.File

internal object FrameGen {
    const val MULT = "framegen_multiplier"
    const val LSFG = "framegen_lsfg"
    const val HARDWARE = "framegen_hardware"
    const val LSFG_HARDWARE = "framegen_lsfg_hardware"
    fun dll(ctx: Context) = File(ctx.noBackupFilesDir, "Lossless.dll")
    fun params(ctx: Context) = File(ctx.noBackupFilesDir, "lsfg-params")
    fun multiplier(ctx: Context) = PreferenceManager.getDefaultSharedPreferences(ctx)
        .getInt(MULT, 2).coerceIn(1, 4)
    fun hardware(ctx: Context) = FrameGenHardware.from(PreferenceManager
        .getDefaultSharedPreferences(ctx).getString(HARDWARE, FrameGenHardware.NPU.value))
    fun lsfgHardware(ctx: Context) = FrameGenHardware.from(PreferenceManager
        .getDefaultSharedPreferences(ctx).getString(LSFG_HARDWARE, FrameGenHardware.NPU.value))

    fun importDll(ctx: Context, uri: Uri) {
        val file = AtomicFile(dll(ctx))
        val output = file.startWrite()
        try {
            requireNotNull(ctx.contentResolver.openInputStream(uri)).use { input ->
                // Read weights or SPIR-V resources only. Never load the Windows library.
                require(input.read() == 77 && input.read() == 90)
                output.write(byteArrayOf(77, 90))
                val buffer = ByteArray(65536)
                var total = 2
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    require(total <= 64 * 1024 * 1024)
                    output.write(buffer, 0, n)
                }
                require(total >= 1024)
            }
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }
}
