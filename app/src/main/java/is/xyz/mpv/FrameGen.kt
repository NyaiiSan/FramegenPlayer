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
    val usable get() = bits and 3 != 0
    val gpuOnly get() = bits and 3 == 1
    val npuOnly get() = bits and 3 == 2
    val fourthCandidate get() = bits and 4 != 0
    val translated get() = bits and 8 != 0

    fun hardware(preferred: FrameGenHardware) = when {
        gpuOnly -> FrameGenHardware.GPU
        npuOnly -> FrameGenHardware.NPU
        else -> preferred
    }

    fun message() = buildString {
        fun status(flag: Int, failure: Int) = when {
            bits and flag != 0 -> "初始化通过"
            bits and failure != 0 -> "本机初始化失败"
            else -> "未找到兼容模型"
        }
        appendLine("NPU · ${status(2, 32)}")
        appendLine("GPU · ${status(1, 16)}")
        if (fourthCandidate) appendLine("检测到疑似 LSFG 4 资源，暂不支持该版本。")
        append(when {
            !usable -> "两种方式均不可用，未替换原文件。"
            gpuOnly -> "将使用 GPU 补帧。"
            npuOnly -> "将使用 NPU 补帧。"
            else -> "将按设置中的硬件偏好补帧。"
        })
    }
}

internal object FrameGen {
    const val MULT = "framegen_multiplier"
    const val LSFG = "framegen_lsfg"
    const val HARDWARE = "framegen_hardware"
    const val LSFG_HARDWARE = "framegen_lsfg_hardware"
    const val LSFG_AUTO_GPU = "framegen_lsfg_auto_gpu"
    fun lsfgKey(mult: Int): String {
        require(mult in 2..4)
        return "${LSFG_HARDWARE}_${mult}x"
    }

    // Migrate before AndroidX inflates ListPreferences and persists XML defaults.
    fun migrateLsfgHardware(ctx: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        if (!prefs.contains(LSFG_HARDWARE)) return
        val old = FrameGenHardware.from(prefs.getString(LSFG_HARDWARE, null))
        val edit = prefs.edit()
        for (mult in 2..4) {
            val key = lsfgKey(mult)
            if (!prefs.contains(key)) edit.putString(key, old.value)
        }
        edit.remove(LSFG_HARDWARE).apply()
    }
    fun flowWidth(ctx: Context) = when (PreferenceManager.getDefaultSharedPreferences(ctx)
        .getString("framegen_lsfg_flow", "1280")) {
        "1024" -> 1024
        "1536" -> 1536
        else -> 1280
    }
    // Older versions only checked shader resources, not device initialization.
    private const val LSFG_FEATURES = "lsfg_dll_features_v3"
    fun dll(ctx: Context) = File(ctx.noBackupFilesDir, "Lossless.dll")
    fun params(ctx: Context) = File(ctx.noBackupFilesDir, "lsfg-params")
    fun multiplier(ctx: Context) = PreferenceManager.getDefaultSharedPreferences(ctx)
        .getInt(MULT, 2).coerceIn(1, 4)
    fun hardware(ctx: Context) = FrameGenHardware.from(PreferenceManager
        .getDefaultSharedPreferences(ctx).getString(HARDWARE, FrameGenHardware.NPU.value))
    fun model(ctx: Context) = LsfgModel(if (dll(ctx).isFile)
        PreferenceManager.getDefaultSharedPreferences(ctx).getInt(LSFG_FEATURES, 0) else 0)
    fun lsfgHardware(ctx: Context, mult: Int = multiplier(ctx)): FrameGenHardware {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        val value = prefs.getString(lsfgKey(mult.coerceIn(2, 4)), prefs.getString(LSFG_HARDWARE, null))
        return model(ctx).hardware(FrameGenHardware.from(value))
    }

    private fun probe(ctx: Context, path: String) =
        MPVLib.probeLsfg(path, Elite.prepareLsfg(ctx)?.absolutePath, params(ctx).absolutePath, flowWidth(ctx))

    fun needsCheck(ctx: Context) = dll(ctx).isFile &&
        !PreferenceManager.getDefaultSharedPreferences(ctx).contains(LSFG_FEATURES)

    @Synchronized fun checkInstalled(ctx: Context, recheck: Boolean): LsfgModel {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        if (!recheck && !needsCheck(ctx)) return model(ctx)
        val model = LsfgModel(probe(ctx, dll(ctx).absolutePath))
        val editor = prefs.edit().putInt(LSFG_FEATURES, model.bits)
        if (recheck && model.usable) editor.putBoolean(LSFG, true)
        editor.apply()
        return model
    }

    @Synchronized fun importDll(ctx: Context, uri: Uri): LsfgModel {
        val model = requireNotNull(ctx.contentResolver.openInputStream(uri)).use {
            stageDll(dll(ctx), it) { path -> probe(ctx, path) }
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
        MPVLib.probeLsfg(null, null, null, 0)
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
