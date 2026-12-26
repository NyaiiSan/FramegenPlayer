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
    // An APK switch can leave a successful DSP probe from the previous build.
    fun forDevice(npuAvailable: Boolean) = if (npuAvailable) this else LsfgModel(bits and 2.inv())

    val third get() = bits and 3 != 0
    val fourthGpu get() = fourthCandidate && bits and 64 != 0
    val usable get() = third || fourthGpu
    fun useFourth(requested: Boolean) = fourthGpu && (requested || !third)
    val gpuOnly get() = bits and 3 == 1
    val npuOnly get() = bits and 3 == 2
    val fourthCandidate get() = bits and 4 != 0
    val translated get() = bits and 8 != 0

    fun hardware(preferred: FrameGenHardware) = when {
        gpuOnly -> FrameGenHardware.GPU
        npuOnly -> FrameGenHardware.NPU
        else -> preferred
    }

    fun message(npuAvailable: Boolean = true) = buildString {
        fun status(flag: Int, failure: Int) = when {
            bits and flag != 0 -> "初始化通过"
            bits and failure != 0 -> "本机初始化失败"
            else -> "未找到兼容模型"
        }
        if (npuAvailable) appendLine("LSFG 3 NPU · ${status(2, 32)}")
        appendLine("LSFG 3 GPU · ${status(1, 16)}")
        if (fourthCandidate) appendLine("LSFG 4 GPU（实验）· ${status(64, 128)}")
        append(when {
            !usable -> "没有通过检查的模型，未替换原文件。"
            fourthGpu && third -> "可在首页切换 LSFG 3 和 LSFG 4。"
            fourthGpu -> "LSFG 4 仅使用 GPU。"
            gpuOnly -> "将使用 GPU 补帧。"
            npuOnly -> "将使用 NPU 补帧。"
            else -> "将按首页所选倍率的硬件偏好补帧。"
        })
    }
}

internal object FrameGen {
    const val MULT = "framegen_multiplier"
    const val LSFG = "framegen_lsfg"
    const val FOURTH = "framegen_lsfg_fourth"
    const val HYBRID = "framegen_lsfg_hybrid"
    const val HARDWARE = "framegen_hardware"
    const val LSFG_HARDWARE = "framegen_lsfg_hardware"
    const val LSFG_AUTO_GPU = "framegen_lsfg_auto_gpu"
    const val ANVIL_AUTO_GPU = "framegen_anvil_auto_gpu"
    fun autoKey(lsfg: Boolean) = if (lsfg) LSFG_AUTO_GPU else ANVIL_AUTO_GPU

    fun hardwareKey(lsfg: Boolean, mult: Int): String {
        require(mult in 2..4)
        return "${if (lsfg) LSFG_HARDWARE else HARDWARE}_${mult}x"
    }

    // Legacy global values remain the default for each untouched multiplier.
    fun savedHardware(ctx: Context, lsfg: Boolean, mult: Int): String? {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        val old = prefs.getString(if (lsfg) LSFG_HARDWARE else HARDWARE, null)
        return prefs.getString(hardwareKey(lsfg, mult), old)
    }

    fun effectiveHardware(ctx: Context, lsfg: Boolean, mult: Int) =
        if (Elite.available(ctx) == null) FrameGenHardware.GPU.value else savedHardware(ctx, lsfg, mult)

    fun preference(ctx: Context, lsfg: Boolean, mult: Int) =
        FrameGenHardware.from(effectiveHardware(ctx, lsfg, mult), mult,
            lsfg && PreferenceManager.getDefaultSharedPreferences(ctx).getBoolean(HYBRID, false))

    fun flowWidth(ctx: Context) = when (PreferenceManager.getDefaultSharedPreferences(ctx)
        .getString("framegen_lsfg_flow", "1280")) {
        "1024" -> 1024
        "1536" -> 1536
        "native" -> -1
        else -> 1280
    }
    // Older versions only checked shader resources, not device initialization.
    private const val LSFG_FEATURES = "lsfg_dll_features_v3"
    private const val GPU_ONLY_PROBE = "lsfg_gpu_only_probe"
    fun dll(ctx: Context) = File(ctx.noBackupFilesDir, "Lossless.dll")
    fun params(ctx: Context) = File(ctx.noBackupFilesDir, "lsfg-params")
    fun multiplier(ctx: Context) = PreferenceManager.getDefaultSharedPreferences(ctx)
        .getInt(MULT, 2).coerceIn(1, 4)
    fun hardware(ctx: Context, mult: Int = multiplier(ctx)) =
        preference(ctx, false, mult.coerceIn(2, 4))
    fun model(ctx: Context) = LsfgModel(if (dll(ctx).isFile)
        PreferenceManager.getDefaultSharedPreferences(ctx).getInt(LSFG_FEATURES, 0) else 0)
        .forDevice(Elite.available(ctx) != null)
    fun fourth(ctx: Context, model: LsfgModel = model(ctx)) =
        model.useFourth(PreferenceManager.getDefaultSharedPreferences(ctx).getBoolean(FOURTH, false))
    fun lsfgHardware(ctx: Context, mult: Int = multiplier(ctx)): FrameGenHardware {
        val model = model(ctx)
        return if (fourth(ctx, model)) FrameGenHardware.GPU
        else model.hardware(preference(ctx, true, mult.coerceIn(2, 4)))
    }

    private fun probe(ctx: Context, path: String) =
        MPVLib.probeLsfg(path, Elite.prepareLsfg(ctx)?.absolutePath, params(ctx).absolutePath,
            flowWidth(ctx).takeIf { it > 0 } ?: 1280)

    fun needsCheck(ctx: Context): Boolean {
        if (!dll(ctx).isFile) return false
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        val bits = prefs.getInt(LSFG_FEATURES, 0)
        return !prefs.contains(LSFG_FEATURES) || (bits and 4 != 0 && bits and (64 or 128) == 0) ||
            (prefs.getBoolean(GPU_ONLY_PROBE, false) && Elite.available(ctx) != null)
    }

    @Synchronized fun checkInstalled(ctx: Context, recheck: Boolean): LsfgModel {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        if (!recheck && !needsCheck(ctx)) return model(ctx)
        val model = LsfgModel(probe(ctx, dll(ctx).absolutePath))
        val editor = prefs.edit().putInt(LSFG_FEATURES, model.bits)
            .putBoolean(GPU_ONLY_PROBE, Elite.available(ctx) == null)
        if (recheck && model.usable) editor.putBoolean(LSFG, true)
        editor.apply()
        return model
    }

    @Synchronized fun importDll(ctx: Context, uri: Uri): LsfgModel {
        val model = requireNotNull(ctx.contentResolver.openInputStream(uri)).use {
            stageDll(dll(ctx), it) { path -> probe(ctx, path) }
        }
        if (model.usable) PreferenceManager.getDefaultSharedPreferences(ctx).edit()
            .putBoolean(GPU_ONLY_PROBE, Elite.available(ctx) == null)
            .putInt(LSFG_FEATURES, model.bits).putBoolean(LSFG, true).apply()
        return model
    }

    @Synchronized fun removeDll(ctx: Context): Boolean {
        val file = dll(ctx)
        if (file.exists() && !file.delete()) return false
        PreferenceManager.getDefaultSharedPreferences(ctx).edit()
            .remove(LSFG_FEATURES).remove(GPU_ONLY_PROBE).remove(FOURTH).putBoolean(LSFG, false).apply()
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
