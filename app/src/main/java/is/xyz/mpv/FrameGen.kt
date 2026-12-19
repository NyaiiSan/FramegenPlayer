package `is`.xyz.mpv

import android.content.Context
import android.net.Uri
import androidx.preference.PreferenceManager
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

// Matches DllFeatures in anvil/lsfg_gpu/lsfg_dll.h. Unknown means a pre-upgrade import.
internal class LsfgModel(val bits: Int) {
    val usable get() = bits and 1 != 0
    val gpuOnly get() = usable && bits and 2 == 0
    val fourthCandidate get() = bits and 4 != 0
    val translated get() = bits and 8 != 0

    fun hardware(preferred: FrameGenHardware) = if (gpuOnly) FrameGenHardware.GPU else preferred

    fun message() = when {
        !usable && fourthCandidate -> "检测到疑似 LSFG 4 资源，缺少可用的兼容模型。已保留原文件"
        !usable -> "没有找到可用的 LSFG 着色器，已保留原文件"
        fourthCandidate && translated -> "使用 LSFG 3 兼容模式 · GPU。尚未启用 LSFG 4"
        translated -> "已转换 LSFG 着色器，当前文件仅支持 GPU"
        gpuOnly -> "已导入，当前文件仅支持 GPU"
        else -> "已导入，首次播放时检查模型和 DSP"
    }
}

internal object FrameGen {
    const val MULT = "framegen_multiplier"
    const val LSFG = "framegen_lsfg"
    const val HARDWARE = "framegen_hardware"
    const val LSFG_HARDWARE = "framegen_lsfg_hardware"
    private const val LSFG_FEATURES = "lsfg_dll_features"
    fun dll(ctx: Context) = File(ctx.noBackupFilesDir, "Lossless.dll")
    fun params(ctx: Context) = File(ctx.noBackupFilesDir, "lsfg-params")
    fun multiplier(ctx: Context) = PreferenceManager.getDefaultSharedPreferences(ctx)
        .getInt(MULT, 2).coerceIn(1, 4)
    fun hardware(ctx: Context) = FrameGenHardware.from(PreferenceManager
        .getDefaultSharedPreferences(ctx).getString(HARDWARE, FrameGenHardware.NPU.value))
    fun model(ctx: Context) = LsfgModel(if (dll(ctx).isFile)
        PreferenceManager.getDefaultSharedPreferences(ctx).getInt(LSFG_FEATURES, 0) else 0)
    fun lsfgHardware(ctx: Context) = model(ctx).hardware(FrameGenHardware.from(PreferenceManager
        .getDefaultSharedPreferences(ctx).getString(LSFG_HARDWARE, FrameGenHardware.NPU.value)))

    @Synchronized fun checkOlderImport(ctx: Context): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        val file = dll(ctx)
        if (!file.isFile || prefs.contains(LSFG_FEATURES)) return false
        val flags = MPVLib.probeLsfg(file.absolutePath)
        prefs.edit().putInt(LSFG_FEATURES, flags).apply()
        return true
    }

    @Synchronized fun importDll(ctx: Context, uri: Uri): LsfgModel {
        val model = requireNotNull(ctx.contentResolver.openInputStream(uri)).use {
            stageDll(dll(ctx), it, MPVLib::probeLsfg)
        }
        if (model.usable) PreferenceManager.getDefaultSharedPreferences(ctx).edit()
            .putInt(LSFG_FEATURES, model.bits).putBoolean(LSFG, true).apply()
        return model
    }

    @Synchronized fun removeDll(ctx: Context): Boolean {
        val file = dll(ctx)
        if (file.exists() && !file.delete()) return false
        PreferenceManager.getDefaultSharedPreferences(ctx).edit()
            .remove(LSFG_FEATURES).putBoolean(LSFG, false).apply()
        MPVLib.probeLsfg(null)
        return params(ctx).deleteRecursively()
    }

    internal fun stageDll(dest: File, input: InputStream, probe: (String) -> Int): LsfgModel {
        val staged = File.createTempFile("lsfg-", ".tmp", dest.parentFile)
        try {
            staged.outputStream().use { output ->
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
                output.fd.sync()
            }
            val model = LsfgModel(probe(staged.absolutePath))
            if (model.usable) {
                Files.move(staged.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING)
            }
            return model
        } finally {
            staged.delete()
        }
    }
}
