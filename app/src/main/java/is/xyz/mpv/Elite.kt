package `is`.xyz.mpv

import android.content.Context
import android.os.Build
import android.system.Os
import android.widget.Toast
import java.io.File

internal object Elite {
    enum class Target(val model: String, val htp: String, val label: String) {
        ELITE("SM8750", "V79", "8 Elite"),
        GEN5("SM8850", "V81", "8 Elite Gen 5"),
        GEN6("SM8950", "V85", "8 Elite Gen 6"),
        GEN6_PRO("SM8975", "V85", "8 Elite Gen 6 Pro")
    }

    val target = Target.entries.firstOrNull {
        val chip = Build.SOC_MODEL.trim().uppercase()
        chip == it.model || chip.startsWith(it.model + "-")
    }

    // The APK's assets are fixed for this process. Do not list assets on each player callback.
    private var hasAssets: Boolean? = null
    @Synchronized fun available(context: Context): Target? {
        val soc = target ?: return null
        if (hasAssets == null) {
            hasAssets = runCatching {
                val files = context.assets.list("anvil/${soc.model}").orEmpty()
                "context.serialized.bin" in files && "libQnnHtp${soc.htp}Skel.so" in files
            }.getOrDefault(false)
        }
        return soc.takeIf { hasAssets == true }
    }

    fun notifyGpuOnly(context: Context) {
        if (available(context) == null) {
            Toast.makeText(context, R.string.framegen_gpu_only, Toast.LENGTH_SHORT).show()
        }
    }

    // Keep the DSP path identical at import and playback. FastRPC sets it once per process.
    @Synchronized fun prepareLsfg(context: Context): File? {
        val soc = available(context) ?: return null
        return runCatching { prepareLsfgFiles(context, soc) }.getOrNull()
    }

    private fun prepareLsfgFiles(context: Context, soc: Target): File {
        val dir = File(context.filesDir, "anvil/${soc.htp}")
        check(dir.isDirectory || dir.mkdirs())
        val tmp = File(dir, "lsfg.tmp")
        context.assets.open("lsfg/libthorflow_skel.so").use { stream ->
            tmp.outputStream().use { stream.copyTo(it) }
        }
        check(tmp.length() > 0 && tmp.renameTo(File(dir, "libthorflow_skel.so")))
        val params = FrameGen.params(context)
        check(params.isDirectory || params.mkdirs())
        return dir
    }

    fun install(context: Context): Boolean {
        // The Vulkan backends also load the user's DLL on devices without HTP assets.
        Os.setenv("FRAMEGEN_LSFG_DLL", FrameGen.dll(context).absolutePath, true)
        val soc = available(context) ?: return false
        val arch = soc.htp
        val dir = File(context.filesDir, "anvil/$arch")
        return runCatching {
            check(dir.isDirectory || dir.mkdirs())
            for (name in listOf("context.serialized.bin", "libQnnHtp${arch}Skel.so")) {
                val temp = File(dir, "$name.tmp")
                context.assets.open("anvil/${soc.model}/$name").use { stream ->
                    temp.outputStream().use { stream.copyTo(it) }
                }
                check(temp.length() > 0 && temp.renameTo(File(dir, name)))
            }
            Os.setenv("QNN_DIR", dir.absolutePath, true)
            Os.setenv("FRAMEGEN_HTP", arch, true)
            if (FrameGen.dll(context).isFile && prepareLsfg(context) != null) {
                Os.setenv("FRAMEGEN_LSFG_PARAMS", FrameGen.params(context).absolutePath, true)
            }
            true
        }.getOrDefault(false)
    }
}
