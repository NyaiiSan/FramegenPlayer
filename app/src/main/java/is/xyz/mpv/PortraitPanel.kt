package `is`.xyz.mpv

import android.text.format.Formatter
import androidx.core.view.isVisible
import `is`.xyz.mpv.databinding.PortraitPanelBinding
import java.util.Locale

internal class PortraitPanel(private val views: PortraitPanelBinding, private val player: MPVView) {
    private var count = 0
    private var current = -1
    // Only read the visible directory entries. A remote directory can contain thousands of files.
    private val rows = PlaylistAdapter({ count }, { current }, player::playlistItem) { index ->
        if (index in 0 until count && index != current) {
            MPVLib.setPropertyInt("playlist-pos", index)
            player.paused = false
        }
    }

    init {
        views.queue.adapter = rows
        views.queue.itemAnimator = null
    }

    fun updateQueue(size: Int, index: Int, reload: Boolean = false) {
        if (!views.root.isVisible) return
        val changed = size != count || index != current
        if (!changed && !reload) return
        val old = current
        val resize = size != count
        count = size.coerceAtLeast(0)
        current = index
        val multiple = count > 1
        views.queue.isVisible = multiple
        views.details.isVisible = !multiple
        views.heading.text = if (multiple) "播放列表  ·  ${(index + 1).coerceIn(0, count)} / $count" else "文件信息"
        views.manage.text = if (multiple) "管理" else "播放列表"
        if (resize || reload) {
            rows.notifyDataSetChanged()
        } else {
            if (old in 0 until count) rows.notifyItemChanged(old)
            if (index in 0 until count) rows.notifyItemChanged(index)
        }
        if (multiple && changed && index in 0 until count) views.queue.scrollToPosition(index)
    }

    fun updateMedia(title: String?, duration: Int, showTitle: Boolean) {
        if (!views.root.isVisible) return
        val w = MPVLib.getPropertyInt("video-params/w")
        val h = MPVLib.getPropertyInt("video-params/h")
        val fps = MPVLib.getPropertyDouble("container-fps") ?: 0.0
        val size = MPVLib.getPropertyDouble("file-size")?.toLong() ?: 0
        val entry = if (current in 0 until count) player.playlistItem(current) else null
        val filename = entry?.title?.takeIf { it.isNotBlank() } ?: title
        views.mediaTitle.text = filename?.substringAfterLast('/')
        views.mediaTitle.isVisible = showTitle && !filename.isNullOrBlank()
        views.summary.text = listOfNotNull(
            if (w != null && h != null && w > 0 && h > 0) "$w × $h" else null,
            if (fps > 0) String.format(Locale.ROOT, "%.3f", fps).trimEnd('0').trimEnd('.') + " fps" else null,
            if (duration > 0) Utils.prettyTime(duration) else null
        ).joinToString("  ·  ")
        views.summary.isVisible = views.summary.text.isNotEmpty()
        views.metadata.text = listOfNotNull(
            MPVLib.getPropertyString("file-format")?.let { "封装格式　${it.uppercase(Locale.ROOT)}" },
            MPVLib.getPropertyString("video-format")?.let { "视频编码　${it.uppercase(Locale.ROOT)}" },
            MPVLib.getPropertyString("audio-codec-name")?.let { "音频编码　${it.uppercase(Locale.ROOT)}" },
            if (size > 0) "文件大小　" + Formatter.formatFileSize(player.context, size) else null
        ).joinToString("\n")
    }
}
