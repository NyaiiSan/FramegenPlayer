package `is`.xyz.mpv

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import androidx.activity.addCallback
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import `is`.xyz.mpv.databinding.DialogNetworkBinding
import `is`.xyz.mpv.databinding.NetworkEntryBinding
import `is`.xyz.mpv.net.NetworkSource.Entry
import `is`.xyz.mpv.net.Share

// Only use favorites saved successfully during this session. A sibling folder
// must not become dependent on the credentials of an unrelated bookmark.
internal fun Map<List<String>, Share>.favoriteFor(path: List<String>): Share? {
    for (depth in path.size downTo 1) {
        get(path.subList(0, depth))?.let { return it }
    }
    return null
}

/** One window owns the path, selection and pending action for a whole browsing session. */
internal class RemoteBrowser(
    context: Context, private val share: Share,
    private val cancel: () -> Unit,
    private val open: (List<String>, Boolean) -> Unit,
    private val scan: (Share, List<String>) -> Unit,
    private val save: (Share, (Boolean) -> Unit) -> Unit
) {
    private val builder = MaterialAlertDialogBuilder(context)
    private val ui = DialogNetworkBinding.inflate(LayoutInflater.from(builder.context))
    val dialog = builder.setView(ui.root).setOnCancelListener { cancel() }.create()
    private var current: List<String>? = null
    val hasDirectory get() = current != null
    fun scanning() = loading(requireNotNull(current), "正在扫描此目录和子目录…")
    private var items = emptyList<Entry>()
    private val scroll = mutableMapOf<List<String>, Int>()
    private val saved = mutableMapOf<List<String>, Share>()

    init {
        ui.close.setOnClickListener { dialog.cancel() }
        ui.up.setOnClickListener { back() }
        dialog.onBackPressedDispatcher.addCallback(dialog) { back() }
        ui.play.setOnClickListener { current?.let { path -> scan(saved.favoriteFor(path) ?: share, path) } }
        ui.list.setOnItemClickListener { _, _, position, _ ->
            val entry = items[position]
            open(requireNotNull(current) + entry.name, entry.directory)
        }
        ui.save.setOnClickListener {
            val path = current ?: return@setOnClickListener
            notice("将在本机加密保存此目录和连接凭据。", "确认收藏") {
                ui.retry.isEnabled = false
                val favorite = Share(share.smb, share.url, share.user, share.password, path = path,
                    allowLanHttp = share.allowLanHttp)
                save(favorite) { ok ->
                    ui.retry.isEnabled = true
                    if (ok) saved[path] = favorite
                    if (dialog.isShowing && current == path && ui.retry.isVisible) display()
                }
            }
        }
    }

    private fun back() {
        val path = current
        when {
            ui.loading.isVisible -> cancelPending()
            ui.retry.isVisible && path != null -> display()
            path.isNullOrEmpty() -> dialog.cancel()
            else -> open(path.dropLast(1), true)
        }
    }

    private fun title(path: List<String>) {
        val root = share.url.substringAfter("://").trimEnd('/')
        ui.path.text = (listOf(root) + path).joinToString(" / ")
    }

    fun loading(path: List<String>, message: String) {
        if (ui.list.isVisible) current?.let { scroll[it] = ui.list.firstVisiblePosition }
        title(path)
        ui.loading.visibility = View.VISIBLE
        ui.up.isVisible = true
        ui.up.setOnClickListener { cancelPending() }
        ui.up.contentDescription = "取消读取"
        ui.play.isEnabled = false
        ui.save.isEnabled = false
        ui.retry.isVisible = false
        ui.notice.isVisible = true
        ui.message.text = message
        ui.list.isVisible = false
    }

    private fun cancelPending() {
        if (current == null) dialog.cancel() else {
            cancel()
            display()
        }
    }

    fun notice(message: String, action: String = "重试", retry: () -> Unit) {
        ui.loading.visibility = View.INVISIBLE
        ui.up.isVisible = true
        ui.up.contentDescription = "返回"
        ui.up.setOnClickListener { back() }
        ui.play.isEnabled = false
        ui.save.isEnabled = false
        ui.notice.isVisible = true
        ui.list.isVisible = false
        ui.message.text = message
        ui.retry.text = action
        ui.retry.isVisible = true
        ui.retry.isEnabled = true
        ui.retry.setOnClickListener { retry() }
    }

    fun showDirectory(path: List<String>, entries: List<Entry>) {
        current = path
        items = entries
        ui.list.adapter = object : BaseAdapter() {
            override fun getCount() = entries.size
            override fun getItem(position: Int) = entries[position]
            override fun getItemId(position: Int) = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = if (convertView == null)
                    NetworkEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
                else NetworkEntryBinding.bind(convertView)
                val entry = entries[position]
                row.name.text = entry.name
                row.icon.setImageResource(
                    if (entry.directory) R.drawable.ic_folder_white_48dp else R.drawable.round_play_arrow_24)
                row.root.contentDescription = if (entry.directory) "文件夹，${entry.name}" else entry.name
                return row.root
            }
        }
        display()
        ui.list.setSelection(scroll[path] ?: 0)
    }

    private fun display() {
        val path = requireNotNull(current)
        title(path)
        ui.loading.visibility = View.INVISIBLE
        ui.up.isVisible = path.isNotEmpty()
        ui.up.contentDescription = "上一级"
        ui.up.setOnClickListener { back() }
        ui.play.isEnabled = items.isNotEmpty()
        ui.save.isVisible = path.isNotEmpty()
        ui.save.isEnabled = path !in saved
        ui.save.text = if (path in saved) "已收藏" else "收藏此处"
        ui.list.isVisible = items.isNotEmpty()
        ui.notice.isVisible = items.isEmpty()
        ui.retry.isVisible = false
        ui.retry.setOnClickListener(null)
        ui.message.text = "文件夹为空"
    }
}
