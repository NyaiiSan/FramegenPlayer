package `is`.xyz.mpv

import `is`.xyz.mpv.databinding.DialogPlaylistBinding
import `is`.xyz.mpv.databinding.DialogPlaylistItemBinding
import android.graphics.Typeface
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView

internal class PlaylistDialog(private val player: MPVView, private val close: () -> Unit) {
    private lateinit var binding: DialogPlaylistBinding

    private var playlist = listOf<MPVView.PlaylistItem>()
    private var selectedIndex = -1

    interface Listeners {
        fun pickFile()
        fun openUrl()
        fun onItemPicked(item: MPVView.PlaylistItem)
    }

    var listeners: Listeners? = null

    fun buildView(layoutInflater: LayoutInflater): View {
        binding = DialogPlaylistBinding.inflate(layoutInflater)

        // Set up recycler view
        binding.list.adapter = PlaylistAdapter({ playlist.size }, { selectedIndex }, { playlist[it] }, ::clickItem)
        binding.closeBtn.setOnClickListener { close() }
        refresh()

        binding.fileBtn.setOnClickListener { listeners?.pickFile() }
        binding.urlBtn.setOnClickListener { listeners?.openUrl() }

        binding.shuffleBtn.setOnClickListener {
            player.changeShuffle(true)
            refresh()
        }
        binding.repeatBtn.setOnClickListener {
            player.cycleRepeat()
            updateRepeat()
        }

        return binding.root
    }

    fun refresh() {
        selectedIndex = MPVLib.getPropertyInt("playlist-pos") ?: -1
        playlist = player.loadPlaylist()
        Log.v(TAG, "PlaylistDialog: loaded ${playlist.size} items")
        binding.list.adapter!!.notifyDataSetChanged()
        val position = playlist.indexOfFirst { it.index == selectedIndex }
        if (position >= 0) binding.list.scrollToPosition(position)
        binding.progress.isVisible = position >= 0
        binding.progress.text = binding.root.context.getString(R.string.queue_progress, position + 1, playlist.size)
        binding.shuffleBtn.apply {
            isEnabled = playlist.size > 1
            isSelected = isEnabled && player.getShuffle()
            contentDescription = context.getString(if (isSelected) R.string.queue_shuffle_on else R.string.queue_shuffle_off)
            tooltipText = contentDescription
        }
        updateRepeat()
    }

    private fun updateRepeat() {
        val repeatState = player.getRepeat()
        binding.repeatBtn.apply {
            isSelected = repeatState > 0
            setIconResource(if (repeatState == 2) R.drawable.ic_repeat_one_24dp else R.drawable.ic_repeat_24dp)
            contentDescription = context.getString(when (repeatState) {
                2 -> R.string.queue_repeat_one
                1 -> R.string.queue_repeat_all
                else -> R.string.queue_repeat_off
            })
            tooltipText = contentDescription
        }
    }

    private fun clickItem(position: Int) {
        val item = playlist.getOrNull(position) ?: return
        listeners?.onItemPicked(item)
    }

    companion object {
        private const val TAG = "mpv"
    }
}

internal class PlaylistAdapter(
    private val count: () -> Int,
    private val selected: () -> Int,
    private val itemAt: (Int) -> MPVView.PlaylistItem,
    private val pick: (Int) -> Unit,
) : RecyclerView.Adapter<PlaylistAdapter.ViewHolder>() {
    class ViewHolder(private val row: DialogPlaylistItemBinding, pick: (Int) -> Unit) :
        RecyclerView.ViewHolder(row.root) {
        init {
            itemView.setOnClickListener {
                if (bindingAdapterPosition != RecyclerView.NO_POSITION) pick(bindingAdapterPosition)
            }
        }

        fun bind(item: MPVView.PlaylistItem, selected: Boolean) {
            itemView.isSelected = selected
            row.number.isVisible = !selected
            row.number.text = (item.index + 1).toString()
            row.current.isVisible = selected
            // Only directory playlists use relative paths as their display titles.
            val title = item.title?.takeIf { it.isNotBlank() } ?: Utils.fileBasename(item.filename)
            val folder = if (item.filename.startsWith("fgvideo://")) title.substringBeforeLast('/', "") else ""
            row.folder.isVisible = folder.isNotEmpty()
            row.folder.text = folder
            row.title.text = if (folder.isEmpty()) title else title.substringAfterLast('/')
            row.title.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    override fun onCreateViewHolder(viewGroup: ViewGroup, viewType: Int): ViewHolder {
        val inflater = LayoutInflater.from(viewGroup.context)
        return ViewHolder(DialogPlaylistItemBinding.inflate(inflater, viewGroup, false), pick)
    }

    override fun onBindViewHolder(viewHolder: ViewHolder, position: Int) {
        val item = itemAt(position)
        viewHolder.bind(item, item.index == selected())
    }

    override fun getItemCount() = count()
}
