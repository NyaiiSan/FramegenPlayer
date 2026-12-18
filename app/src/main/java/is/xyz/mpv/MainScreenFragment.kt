package `is`.xyz.mpv

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.preference.PreferenceManager
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import `is`.xyz.mpv.databinding.FavoriteRowBinding
import `is`.xyz.mpv.databinding.FragmentMainScreenBinding
import `is`.xyz.mpv.net.Favorites
import `is`.xyz.mpv.net.NetworkSource
import `is`.xyz.mpv.net.Share
import `is`.xyz.mpv.preferences.PreferenceActivity
import java.util.concurrent.Executors

class MainScreenFragment : Fragment(R.layout.fragment_main_screen) {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var dialog: AlertDialog? = null
    @Volatile private var generation = 0
    private val ui get() = FragmentMainScreenBinding.bind(requireView())
    private val prefs get() = PreferenceManager.getDefaultSharedPreferences(requireContext())
    private val store by lazy { Favorites(requireContext().applicationContext) }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) startActivity(Intent(requireContext(), MPVActivity::class.java)
            .setAction(Intent.ACTION_VIEW).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val app = requireContext().applicationContext
            scanDirectory { check -> DirectoryQueue.local(app, uri, check) }
        }
    }

    private val dllPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val app = requireContext().applicationContext
            worker.execute {
                val ok = runCatching { FrameGen.importDll(app, uri) }.isSuccess
                if (ok) PreferenceManager.getDefaultSharedPreferences(app).edit()
                    .putBoolean(FrameGen.LSFG, true).apply()
                main.post {
                    if (view != null) {
                        refreshEngine()
                        toast(if (ok) "已导入，首次播放时检查模型和 DSP" else "导入失败，请选择 64 MiB 以内的 Lossless.dll")
                    }
                }
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        Utils.handleInsetsAsPadding(view)
        val screen = ui
        screen.local.setOnClickListener { picker.launch(arrayOf("video/*")) }
        screen.folder.setOnClickListener { folderPicker.launch(null) }
        screen.smb.setOnClickListener { connect(true) }
        screen.webdav.setOnClickListener { connect(false) }
        screen.settings.setOnClickListener { startActivity(Intent(requireContext(), PreferenceActivity::class.java)) }
        screen.engine.setOnClickListener { selectEngine() }
        screen.rates.addOnButtonCheckedListener { group, id, checked ->
            if (checked) prefs.edit().putInt(FrameGen.MULT, group.indexOfChild(group.findViewById(id)) + 1).apply()
        }
        refreshEngine()
        refreshFavorites()
    }

    override fun onResume() {
        super.onResume()
        val rates = ui.rates
        rates.check(rates.getChildAt(FrameGen.multiplier(requireContext()) - 1).id)
        refreshEngine()
        refreshHistory()
    }

    private fun refreshEngine() {
        val ctx = requireContext()
        val arch = Elite.available(ctx)
        val anvilHardware = FrameGen.hardware(ctx)
        val lsfgHardware = FrameGen.lsfgHardware(ctx)
        val backend = FrameGenRouting.select(
            anvilHardware, lsfgHardware,
            prefs.getBoolean(FrameGen.LSFG, false), FrameGen.dll(ctx).isFile,
        )
        val canPlay = arch != null || backend == FrameGenBackend.ANVIL_GPU ||
            backend == FrameGenBackend.LSFG_GPU_COMPAT
        val mode = when (backend) {
            FrameGenBackend.LSFG_NPU -> "LSFG · NPU / Hexagon Tier 2"
            FrameGenBackend.LSFG_GPU_COMPAT -> "LSFG · GPU（ANVIL 兼容）"
            FrameGenBackend.ANVIL_GPU -> "ANVIL · GPU"
            FrameGenBackend.ANVIL_NPU -> "ANVIL · NPU"
        }
        val screen = ui
        screen.device.text = when {
            arch != null -> "骁龙 ${arch.label}   ·   Hexagon ${arch.htp}   ·   $mode"
            backend == FrameGenBackend.LSFG_GPU_COMPAT -> "未适配 NPU   ·   LSFG GPU 使用 ANVIL Vulkan 兼容补帧"
            backend == FrameGenBackend.ANVIL_GPU -> "未适配 NPU   ·   ANVIL 使用 Vulkan GPU 补帧"
            else -> "此安装包未包含本机的 NPU 型号，请在设置中选择 GPU 或检查构建选项"
        }
        listOf(screen.local, screen.folder, screen.smb, screen.webdav).forEach { it.isEnabled = canPlay }
        screen.engine.isEnabled = arch != null
        screen.engine.text = when (backend) {
            FrameGenBackend.LSFG_NPU -> "LSFG NPU  ▾"
            FrameGenBackend.LSFG_GPU_COMPAT -> "LSFG GPU  ▾"
            FrameGenBackend.ANVIL_GPU -> "GPU 补帧  ▾"
            FrameGenBackend.ANVIL_NPU -> "NPU 补帧  ▾"
        }
        screen.hint.text = when (backend) {
            FrameGenBackend.LSFG_NPU -> "Hexagon Tier 2 · 3×/4× 使用重叠输出与 CPU 转换 · 720p / 1080p SDR"
            FrameGenBackend.LSFG_GPU_COMPAT -> "LSFG 已选 GPU：当前使用 ANVIL Vulkan 兼容补帧，不加载 LSFG 权重 · 1080p SDR"
            FrameGenBackend.ANVIL_GPU ->
                "ANVIL · Vulkan GPU 生成全部中间帧 · 1080p SDR，最高 31 fps"
            FrameGenBackend.ANVIL_NPU -> "ANVIL · NPU 生成中点，GPU 生成其余时刻 · 1080p SDR，最高 31 fps"
        }
    }

    private fun selectEngine() {
        val ctx = requireContext()
        val backend = if (FrameGen.hardware(ctx) == FrameGenHardware.GPU) "GPU" else "NPU"
        val lsfgBackend = when (FrameGen.lsfgHardware(ctx)) {
            FrameGenHardware.GPU -> "LSFG · GPU（ANVIL 兼容）"
            FrameGenHardware.NPU -> "LSFG · NPU / Hexagon Tier 2"
        }
        val installed = Elite.available(ctx) != null && FrameGen.dll(ctx).isFile
        val choices = if (installed)
            arrayOf("ANVIL · $backend", lsfgBackend, "更换 Lossless.dll", "删除 DLL 和模型缓存")
        else arrayOf("ANVIL · $backend", "导入 Lossless.dll 使用 LSFG")
        dialog = MaterialAlertDialogBuilder(ctx).setTitle("补帧引擎").setItems(choices) { _, i ->
            when {
                i == 0 -> {
                    prefs.edit().putBoolean(FrameGen.LSFG, false).apply()
                    refreshEngine()
                }
                i == 1 && installed -> {
                    prefs.edit().putBoolean(FrameGen.LSFG, true).apply()
                    refreshEngine()
                }
                i == 3 -> {
                    dialog = MaterialAlertDialogBuilder(ctx).setTitle("删除 LSFG 数据？")
                        .setMessage("删除应用内的 DLL 副本和模型缓存，切换回 ANVIL。")
                        .setNegativeButton("取消", null).setPositiveButton("删除") { _, _ ->
                            prefs.edit().putBoolean(FrameGen.LSFG, false).apply()
                            worker.execute {
                                val ok = FrameGen.dll(ctx).delete() && FrameGen.params(ctx).deleteRecursively()
                                main.post {
                                    if (view != null) {
                                        refreshEngine()
                                        if (!ok) toast("未能完全删除，请重试")
                                    }
                                }
                            }
                        }.show()
                }
                else -> dialog = MaterialAlertDialogBuilder(ctx).setTitle("导入 LSFG 模型")
                    .setMessage("请选择你自己拥有的 Lossless.dll。文件仅用于本机读取权重。需要设备允许 DSP 访问，首次加载可能需要几秒。不支持时将尝试 ANVIL。")
                    .setNegativeButton("取消", null).setPositiveButton("选择文件") { _, _ ->
                        dllPicker.launch(arrayOf("*/*"))
                    }.show()
            }
        }.show()
    }

    private fun toast(text: String) = Toast.makeText(requireContext(), text, Toast.LENGTH_LONG).show()

    private fun refreshHistory() {
        val owner = requireView()
        val app = requireContext().applicationContext
        DirectoryHistory.read(app) { result ->
            if (view !== owner) return@read
            val screen = ui
            val record = result.getOrNull()
            screen.history.removeAllViews()
            screen.historyEmpty.isVisible = record == null && result.isSuccess
            if (screen.historyEmpty.isVisible) return@read
            val row = FavoriteRowBinding.inflate(layoutInflater, screen.history, false)
            row.title.text = record?.origin?.title ?: "无法读取历史播放目录"
            row.address.text = if (record == null) "请清除记录后重新选择目录" else
                "${record.origin.type.label}  ·  ${record.index + 1}/${record.videos.size}  ·  ${record.videos[record.index].name}"
            row.address.maxLines = 2
            row.address.ellipsize = android.text.TextUtils.TruncateAt.END
            if (record != null && screen.local.isEnabled) {
                row.root.setOnClickListener { openHistory(record) }
            }
            row.manage.setOnClickListener {
                val menu = MaterialAlertDialogBuilder(requireContext()).setTitle("历史播放目录")
                    .setMessage("清除记录会移除上次的播放列表，保留视频文件和网络收藏。")
                    .setNegativeButton("取消", null)
                    .setNeutralButton("清除记录") { _, _ ->
                        DirectoryHistory.clear(app) { if (view === owner) refreshHistory() }
                    }
                if (record != null && screen.local.isEnabled)
                    menu.setPositiveButton("重新扫描") { _, _ -> openHistory(record, true) }
                dialog = menu.show()
            }
            screen.history.addView(row.root)
        }
    }

    private fun openHistory(record: DirectoryRecord, rescan: Boolean = false) {
        val origin = record.origin
        if (origin.type == DirectoryType.LOCAL) {
            playHistory(record, rescan, null)
            return
        }
        val favorites = store
        val request = ++generation
        worker.execute {
            val saved = runCatching { favorites.read(origin.favorite) }.getOrNull()?.takeIf(origin::matches)
            main.post {
                if (request != generation || view == null || dialog?.isShowing == true) return@post
                val smb = origin.type == DirectoryType.SMB
                when {
                    saved != null -> playHistory(record, rescan, saved)
                    origin.login -> connect(smb, history = record, rescan = rescan)
                    else -> playHistory(record, rescan, Share(smb, origin.address, "", ""))
                }
            }
        }
    }

    private fun playHistory(record: DirectoryRecord, rescan: Boolean, share: Share?, save: Boolean = false) {
        val app = requireContext().applicationContext
        val origin = record.origin
        scanDirectory(restoring = !rescan, previous = record.videos[record.index],
            saveAfterOpen = if (save) share else null,
            onFailure = {
                val local = origin.type == DirectoryType.LOCAL
                val message = if (local) "目录权限已失效或视频已移动，请重新选择目录。"
                    else "无法打开上次的视频，请检查网络、登录信息或重新扫描目录。"
                val menu = MaterialAlertDialogBuilder(requireContext()).setTitle("无法恢复播放列表")
                    .setMessage(message).setNegativeButton("关闭", null)
                if (local) menu.setPositiveButton("重新选择") { _, _ -> folderPicker.launch(Uri.parse(origin.address)) }
                else if (!rescan) menu.setPositiveButton("重新扫描") { _, _ -> openHistory(record, true) }
                dialog = menu.show()
            }) { check ->
            when {
                !rescan -> DirectoryQueue.restore(app, record, share, check)
                share != null -> DirectoryQueue.network(app, share, origin.path, check)
                else -> DirectoryQueue.local(app, Uri.parse(origin.address), check)
            }
        }
    }

    private fun refreshFavorites() {
        val owner = requireView()
        val favorites = store
        worker.execute {
            // Keep only display fields in the home screen's click listeners.
            val rows = favorites.ids().map { id ->
                id to runCatching {
                    val share = favorites.read(id)
                    val address = (if (share.smb) "SMB" else "WebDAV") + "  ·  " +
                        (listOf(share.url.trimEnd('/')) + share.path).joinToString("/")
                    share.title to address
                }.getOrNull()
            }.sortedBy { it.second?.first }
            main.post {
                if (view !== owner) return@post
                val screen = ui
                screen.empty.isVisible = rows.isEmpty()
                screen.favorites.removeAllViews()
                for ((id, display) in rows) {
                    val row = FavoriteRowBinding.inflate(layoutInflater, screen.favorites, false)
                    row.title.text = display?.first ?: "收藏已失效"
                    row.address.text = display?.second ?: "无法解密，请移除后重新添加"
                    if (display != null && screen.local.isEnabled)
                        row.root.setOnClickListener { loadFavorite(id, false) }
                    row.manage.setOnClickListener { loadFavorite(id, true) }
                    screen.favorites.addView(row.root)
                }
            }
        }
    }

    private fun loadFavorite(id: String, edit: Boolean) {
        val request = ++generation
        worker.execute {
            val share = runCatching { store.read(id) }.getOrNull()
            main.post {
                if (request != generation || view == null || dialog?.isShowing == true) return@post
                if (edit || share == null) manage(id, share) else browse(share, share.path)
            }
        }
    }

    private fun manage(id: String, share: Share?) {
        val ctx = requireContext()
        val menu = MaterialAlertDialogBuilder(ctx).setTitle(share?.title ?: "收藏已失效")
            .setMessage("移除收藏会同时删除保存的连接凭据。")
            .setNegativeButton("取消", null)
            .setNeutralButton("移除收藏") { _, _ ->
                worker.execute {
                    store.delete(id)
                    main.post { if (view != null) refreshFavorites() }
                }
            }
        if (share != null && ui.local.isEnabled)
            menu.setPositiveButton("编辑") { _, _ -> connect(share.smb, share) }
        dialog = menu.show()
    }

    private fun connect(smb: Boolean, old: Share? = null, history: DirectoryRecord? = null, rescan: Boolean = false) {
        val ctx = requireContext()
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 0, pad, 0)
        }
        fun input(label: String, value: String = "", variation: Int = 0): TextInputEditText {
            val field = TextInputLayout(ctx).apply {
                hint = label
                boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
                setPadding(0, pad / 2, 0, 0)
            }
            val edit = TextInputEditText(field.context).apply {
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or variation
                isSaveEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                setText(value)
            }
            field.addView(edit)
            box.addView(field)
            return edit
        }
        val address = input(if (smb) "smb://主机/共享名" else "WebDAV 地址（HTTPS 或局域网 HTTP）",
            history?.origin?.address ?: old?.url.orEmpty(), InputType.TYPE_TEXT_VARIATION_URI)
        address.isEnabled = history == null
        val user = input(if (smb) "用户名或 域\\用户名（可选）" else "用户名（可选）", old?.user.orEmpty())
        val password = input(if (old == null) "密码" else "密码（地址和账户不变时留空沿用）",
            variation = InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val save = MaterialCheckBox(ctx).apply {
            text = "加入收藏夹，在本机加密保存路径和凭据"
            isChecked = old != null
            isEnabled = old == null
            box.addView(this)
        }
        val label = input("收藏名称（可选）", old?.name.orEmpty())
        val labelField = box.getChildAt(box.childCount - 1)
        labelField.isVisible = save.isChecked
        save.setOnCheckedChangeListener { _, checked -> labelField.isVisible = checked }
        dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(if (history != null) "登录后恢复播放列表" else if (smb) "连接 SMB 共享" else "连接 WebDAV 目录")
            .setView(ScrollView(ctx).apply { addView(box) })
            .setNegativeButton("取消", null)
            .setPositiveButton(if (history != null) "继续播放" else if (old == null) "浏览" else "验证并保存") { _, _ ->
                val url = address.text.toString().trim()
                val login = user.text.toString().trim()
                val secret = password.text.toString().ifEmpty {
                    if (old != null && old.url == url && old.user == login) old.password else ""
                }
                password.text?.clear()
                val plain = !smb && url.startsWith("http:", ignoreCase = true) &&
                    (login.isNotEmpty() || secret.isNotEmpty())
                fun start() {
                    val share = Share(smb, url, login, secret, label.text.toString().trim(),
                        old?.id ?: java.util.UUID.randomUUID().toString(),
                        history?.origin?.path ?: if (old != null && old.url == url) old.path else emptyList(), plain)
                    if (history != null) {
                        val updated = history.copy(origin = DirectoryOrigin.network(share, share.path))
                        playHistory(updated, rescan, share, save.isChecked)
                    } else browse(share, share.path, save = save.isChecked)
                }
                if (!plain) start() else {
                    dialog = MaterialAlertDialogBuilder(ctx).setTitle("允许局域网 HTTP 认证？")
                        .setMessage("账号、密码和视频将以明文传输，局域网内可能被窃听或篡改。仅在可信网络连接自己的设备。收藏后将记住此选择。")
                        .setNegativeButton("取消", null).setPositiveButton("允许连接") { _, _ -> start() }.show()
                }
            }.show()
    }

    private fun scanDirectory(
        restoring: Boolean = false, previous: VideoRef? = null,
        saveAfterOpen: Share? = null, onFailure: (() -> Unit)? = null,
        scan: (() -> Unit) -> DirectoryQueue.Scan
    ) {
        val ctx = requireContext()
        val app = ctx.applicationContext
        val request = ++generation
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(if (restoring) "恢复播放列表" else "扫描视频")
            .setMessage(if (restoring) "正在打开上次的视频…" else "正在读取当前目录和子目录…")
            .setNegativeButton("取消") { _, _ -> generation++ }
            .setOnCancelListener { generation++ }.show()
        worker.execute {
            val check = {
                if (request != generation || Thread.currentThread().isInterrupted)
                    throw java.util.concurrent.CancellationException()
            }
            val result = runCatching {
                val videos = scan(check)
                check()
                val token = if (videos.items.isEmpty()) null else DirectoryQueue.prepare(app, videos, previous, check)
                Triple(token, videos.items.size, videos.unreadable)
            }.getOrNull()
            main.post {
                if (request != generation || view == null) {
                    result?.first?.let(DirectoryQueue::discard)
                    return@post
                }
                dialog?.dismiss()
                dialog = null
                val token = result?.first
                when {
                    onFailure != null && (result == null || token == null && result.third > 0) -> onFailure()
                    result == null -> toast("扫描失败，请检查目录权限和网络")
                    token == null && result.third > 0 -> toast("未找到可播放视频，部分目录无法读取")
                    token == null -> toast("目录中没有视频")
                    else -> {
                        val warning = if (result.third == 0) "" else "，有 ${result.third} 个目录未完整读取"
                        if (saveAfterOpen != null) saveFavorite(saveAfterOpen)
                        if (!restoring) toast("已添加 ${result.second} 个视频$warning")
                        DirectoryQueue.launch(ctx, token)
                    }
                }
            }
        }
    }

    private fun browse(share: Share, path: List<String>, directory: Boolean = true, save: Boolean = false) {
        val ctx = requireContext()
        val app = ctx.applicationContext
        val request = ++generation
        dialog = MaterialAlertDialogBuilder(ctx).setMessage("正在读取网络存储…")
            .setNegativeButton("取消") { _, _ -> generation++ }
            .setOnCancelListener { generation++ }.show()
        worker.execute {
            var fd: ParcelFileDescriptor? = null
            var entries = emptyList<NetworkSource.Entry>()
            val failure = runCatching {
                val source = share.open()
                try {
                    if (directory) {
                        entries = source.list(path).sortedWith(
                            compareByDescending<NetworkSource.Entry> { it.directory }.thenBy { it.name.lowercase() })
                    } else {
                        fd = RemotePlayback.descriptor(app, source, source.open(path))
                    }
                } finally {
                    if (fd == null) source.close()
                }
            }.exceptionOrNull()
            main.post {
                if (request != generation || view == null) {
                    fd?.close()
                    return@post
                }
                dialog?.dismiss()
                dialog = null
                if (failure != null) {
                    val message = when {
                        failure.message?.startsWith("WebDAV ") == true -> failure.message
                        failure.message?.startsWith("使用账号") == true -> failure.message
                        else -> "读取失败，请检查共享路径、账户、证书和网络"
                    }
                    toast(message ?: "连接失败")
                } else if (fd != null) {
                    RemotePlayback.launch(ctx, requireNotNull(fd))
                } else {
                    if (save) saveFavorite(share)
                    val names = entries.map { if (it.directory) "▸  ${it.name}" else it.name }
                    val builder = MaterialAlertDialogBuilder(ctx).setTitle(path.lastOrNull() ?: share.title)
                        .setNegativeButton("关闭", null)
                    if (path.isNotEmpty()) {
                        builder.setNeutralButton("上一级") { _, _ -> browse(share, path.dropLast(1)) }
                        builder.setPositiveButton("收藏此处") { _, _ ->
                            dialog = MaterialAlertDialogBuilder(ctx).setTitle("收藏此目录？")
                                .setMessage("将在本机加密保存此路径和连接凭据。")
                                .setNegativeButton("取消", null).setPositiveButton("收藏") { _, _ ->
                                    saveFavorite(Share(share.smb, share.url, share.user, share.password,
                                        path = path, allowLanHttp = share.allowLanHttp))
                                }.show()
                        }
                    }
                    if (names.isEmpty()) builder.setMessage("文件夹为空")
                    else builder.setItems((listOf("▶  播放整个目录（含子目录）") + names).toTypedArray()) { _, index ->
                        if (index == 0) {
                            scanDirectory { check -> DirectoryQueue.network(app, share, path, check) }
                        } else {
                            val entry = entries[index - 1]
                            browse(share, path + entry.name, entry.directory)
                        }
                    }
                    dialog = builder.show()
                }
            }
        }
    }

    private fun saveFavorite(share: Share) {
        val favorites = store
        worker.execute {
            val ok = runCatching { favorites.save(share) }.isSuccess
            main.post {
                if (view != null) {
                    if (ok) refreshFavorites() else toast("无法加密保存，本次仅临时连接")
                }
            }
        }
    }

    override fun onDestroyView() {
        generation++
        dialog?.dismiss()
        dialog = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }
}
