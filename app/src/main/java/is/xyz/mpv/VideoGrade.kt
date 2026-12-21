package `is`.xyz.mpv

import androidx.annotation.StringRes
import java.io.File
import java.io.IOException

internal enum class VideoLook(val key: String, @StringRes val title: Int) {
    ORIGINAL("", R.string.look_original),
    CRIMSON("crimson", R.string.look_crimson),
    SILVER("silver", R.string.look_silver),
    EMBER("ember", R.string.look_ember),
    DUSK("dusk", R.string.look_dusk),
    AMBER("amber", R.string.look_amber),
    MIST("mist", R.string.look_mist);

    companion object {
        fun fromKey(key: String?) = entries.firstOrNull { it.key == key } ?: ORIGINAL
    }
}

/** Only an explicit Apply commits a preview. HDR and file transitions suspend it. */
internal class GradePreview(private var saved: VideoGrade) {
    var selection = saved
    var input: FrameGenInput? = null
    val available get() = input?.let { it.ready && !it.hdr } == true
    val target get() = selection.effective(available)

    fun sync(grade: VideoGrade, editing: Boolean) {
        saved = grade
        if (!editing) selection = grade
    }

    fun commit(tapped: VideoGrade, loaded: VideoGrade): VideoGrade? {
        if (!available || tapped != target || loaded != tapped) return null
        saved = tapped
        return saved
    }

    fun dismiss() { selection = saved }
}

internal data class VideoGrade(val look: VideoLook = VideoLook.ORIGINAL, val strength: Int = 100) {
    init { require(strength in 0..100 && strength % 5 == 0) }

    fun effective(sdr: Boolean) =
        if (!sdr || look == VideoLook.ORIGINAL || strength == 0) VideoGrade() else this

    // Blend with the identity cube once per change. gpu-next does the per-pixel
    // lookup in gamma-encoded RGB on both decoded and generated video frames.
    fun cube(rgb: ByteArray): String {
        val edge = 17
        require(rgb.size == edge * edge * edge * 3)
        return buildString(110000) {
            append("LUT_3D_SIZE 17\n")
            for (i in rgb.indices) {
                val node = i / 3
                val axis = when (i % 3) {
                    0 -> node % edge
                    1 -> node / edge % edge
                    else -> node / (edge * edge)
                }
                val identity = axis.toFloat() / (edge - 1)
                val graded = (rgb[i].toInt() and 255) / 255f
                val value = ((100 - strength) * identity + strength * graded) / 100f
                // Fixed decimal format independent of the device locale.
                val fixed = (value * 10000 + 0.5f).toInt()
                if (fixed == 10000) append("1.0000") else {
                    append("0.")
                    if (fixed < 1000) append('0')
                    if (fixed < 100) append('0')
                    if (fixed < 10) append('0')
                    append(fixed)
                }
                append(if (i % 3 == 2) '\n' else ' ')
            }
        }
    }

    fun materialize(cache: File, rgb: ByteArray): File {
        // mpv caches a LUT by filename. Never rewrite an active path in place.
        val file = File(cache, "${look.key}-$strength-${rgb.contentHashCode()}.cube")
        if (file.isFile) return file
        val temp = File.createTempFile("grade-", ".tmp", cache)
        try {
            temp.writeText(cube(rgb), Charsets.US_ASCII)
            if (!temp.renameTo(file)) throw IOException("Cannot cache video LUT")
        } finally {
            temp.delete()
        }
        return file
    }
}
