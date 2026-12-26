package `is`.xyz.mpv

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.preference.PreferenceManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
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

    private var reselecting: DirectoryRecord? = null
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val previous = reselecting?.takeIf { it.origin.address == uri?.toString() }
        reselecting = null
        if (uri != null) {
            val app = requireContext().applicationContext
            scanDirectory(previous = previous) { check ->
                DirectoryQueue.local(app, uri, check)
            }
        }
    }

    private val exportPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        if (it != null) backupDialog(it, false)
    }
    private val importPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) backupDialog(it, true)
    }

    private fun backupDialog(uri: Uri, restore: Boolean) {
        val owner = requireView()
        dialog = BackupDialog(requireContext(), worker, store) {
            if (view === owner) {
                refreshHistory()
                refreshFavorites()
            }
        }.show(uri, restore)
    }

    private val dllPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) checkModel(uri)
    }

    private var checkingModel = false

    private fun checkModel(uri: Uri? = null, recheck: Boolean = false) {
        if (checkingModel) return
        val app = requireContext().applicationContext
        checkingModel = true
        refreshEngine()
        worker.execute {
            val model = runCatching {
                if (uri != null) FrameGen.importDll(app, uri) else FrameGen.checkInstalled(app, recheck)
            }.getOrNull()
            main.post {
                checkingModel = false
                if (view == null) return@post
                refreshEngine()
                if (uri == null && !recheck && model?.usable == true) return@post
                val title = when {
                    recheck && model?.usable == true -> "LSFG 检查通过"
                    model?.usable == true -> "LSFG 导入成功"
                    uri == null -> "已有的 LSFG 模型未通过检查"
                    else -> "无法导入 Lossless.dll"
                }
                val message = model?.message(Elite.available(app) != null)
                    ?: "无法完成检查，请重新选择 64 MiB 以内的 Lossless.dll。"
                if (dialog?.isShowing == true || !isResumed) {
                    toast("$title\n$message")
                } else {
                    dialog = MaterialAlertDialogBuilder(requireContext()).setTitle(title)
                        .setMessage(message).setPositiveButton("知道了", null).show()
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
        screen.backup.setOnClickListener {
            dialog = MaterialAlertDialogBuilder(requireContext()).setTitle("收藏与播放历史")
                .setMessage("覆盖安装通常保留数据。卸载或清空数据前，请将收藏和历史播放目录导出到应用外，重装后再恢复。备份不含视频。")
                .setNegativeButton("取消", null)
                .setNeutralButton("恢复备份") { _, _ -> importPicker.launch(arrayOf("*/*")) }
                .setPositiveButton("导出备份") { _, _ -> exportPicker.launch("FrameGen.fgbackup") }
                .show()
        }
        screen.settings.setOnClickListener { startActivity(Intent(requireContext(), PreferenceActivity::class.java)) }
        screen.engine.setOnClickListener { selectEngine() }
        for (index in 0 until screen.rates.childCount) {
            screen.rates.getChildAt(index).setOnClickListener {
                prefs.edit().putInt(FrameGen.MULT, index + 1).apply()
                refreshEngine()
            }
        }
        refreshEngine()
        refreshFavorites()
        if (FrameGen.needsCheck(requireContext())) checkModel()
    }

    override fun onResume() {
        super.onResume()
        refreshEngine()
        refreshHistory()
    }

    private fun refreshEngine() {
        val ctx = requireContext()
        val npuAvailable = Elite.available(ctx) != null
        val screen = ui
        val mult = FrameGen.multiplier(ctx)
        val model = FrameGen.model(ctx)
        val lsfg = prefs.getBoolean(FrameGen.LSFG, false) && model.usable
        val fourth = lsfg && FrameGen.fourth(ctx, model)
        val engine = if (fourth) "LSFG 4" else if (lsfg) "LSFG 3" else "ANVIL"
        screen.device.text = Elite.target?.let { "骁龙 ${it.label}" }
            ?: Build.SOC_MODEL.trim().takeUnless { it.isEmpty() || it.equals(Build.UNKNOWN, true) }
            ?: Build.MODEL
        screen.engine.isEnabled = !checkingModel
        screen.engine.text = if (checkingModel) "正在检查 LSFG…" else "$engine  ▾"
        screen.engine.contentDescription = if (checkingModel) screen.engine.text else "选择补帧算法，当前 $engine"
        screen.rates.showChoice(mult - 1)

        val choice = HomeHardware.resolve(mult, lsfg, model, !checkingModel, fourth, npuAvailable) {
            FrameGen.preference(ctx, lsfg, mult)
        }
        val hybrid = npuAvailable && lsfg && !fourth && model.third && !model.gpuOnly && !model.npuOnly &&
            prefs.getBoolean(FrameGen.HYBRID, false)
        screen.hardwareHybrid.visibility = if (hybrid) View.VISIBLE else View.GONE
        screen.hardware.showChoice(choice.selected?.ordinal, choice.key != null)
        val opacity = if (choice.selected == null) 0.38f else 1f
        screen.hardware.animate().cancel()
        if (screen.hardware.isLaidOut) screen.hardware.animate().alpha(opacity).setDuration(160).start()
        else screen.hardware.alpha = opacity
        screen.hint.text = when {
            mult == 1 -> "补帧已关闭"
            checkingModel -> "正在验证本机模型"
            !npuAvailable -> getString(R.string.framegen_gpu_only)
            fourth -> "实验功能 · 仅 GPU · 最高 4K SDR"
            lsfg && model.gpuOnly -> "当前模型仅支持 GPU"
            lsfg && model.npuOnly -> "当前模型仅支持 NPU"
            choice.selected == FrameGenHardware.HYBRID -> "NPU 估计运动 · GPU 合成画面"
            lsfg -> "最高 4K SDR · 16:9"
            else -> "1080p SDR"
        }

        // Bind the key to the displayed engine and rate. Animation and state restoration never write.
        fun choose(value: FrameGenHardware) {
            val key = choice.key ?: return
            prefs.edit().putString(key, value.value).apply()
            refreshEngine()
        }
        screen.hardwareNpu.setOnClickListener { choose(FrameGenHardware.NPU) }
        screen.hardwareHybrid.setOnClickListener { if (hybrid) choose(FrameGenHardware.HYBRID) }
        screen.hardwareGpu.setOnClickListener { choose(FrameGenHardware.GPU) }
    }

    private fun selectEngine() {
        val ctx = requireContext()
        val model = FrameGen.model(ctx)
        val installed = FrameGen.dll(ctx).isFile
        val choices = mutableListOf("ANVIL")
        fun option(show: Boolean, label: String): Int {
            if (!show) return -1
            choices.add(label)
            return choices.lastIndex
        }
        val third = option(installed && model.third, "LSFG 3")
        val fourth = option(installed && model.fourthGpu, "LSFG 4（实验）")
        val check = option(installed && (!model.usable || model.fourthCandidate && !model.fourthGpu),
            "重新检查已有的 Lossless.dll")
        choices.add(if (installed) "更换 Lossless.dll" else "导入 Lossless.dll 使用 LSFG")
        val remove = option(installed, "删除 DLL 和模型缓存")
        dialog = MaterialAlertDialogBuilder(ctx).setTitle("补帧算法").setItems(choices.toTypedArray()) { _, i ->
            when {
                i == 0 -> {
                    prefs.edit().putBoolean(FrameGen.LSFG, false).apply()
                    refreshEngine()
                }
                i == check -> checkModel(recheck = true)
                i == third || i == fourth -> {
                    prefs.edit().putBoolean(FrameGen.LSFG, true)
                        .putBoolean(FrameGen.FOURTH, i == fourth).apply()
                    refreshEngine()
                }
                i == remove -> {
                    dialog = MaterialAlertDialogBuilder(ctx).setTitle("删除 LSFG 数据？")
                        .setMessage("删除应用内的 DLL 副本和模型缓存，切换回 ANVIL。")
                        .setNegativeButton("取消", null).setPositiveButton("删除") { _, _ ->
                            worker.execute {
                                val ok = runCatching { FrameGen.removeDll(ctx) }.getOrDefault(false)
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
                    .setMessage("请选择你自己拥有且来源可信的 Lossless.dll。播放器会在本机检查 LSFG 3 和 LSFG 4（实验，仅 GPU）。首次编译可能需要几十秒，至少一项通过后才会替换原文件。")
                    .setNegativeButton("取消", null).setPositiveButton("选择文件") { _, _ ->
                        dllPicker.launch(arrayOf("*/*"))
                    }.show()
            }
        }.show()
    }

    private fun toast(text: String) = Toast.makeText(requireContext(), text, Toast.LENGTH_LONG).show()

    private var historyExpanded = false

    private fun refreshHistory() {
        val owner = requireView()
        DirectoryHistory.list(requireContext().applicationContext) { result ->
            if (view !== owner) return@list
            val entries = result.getOrNull().orEmpty()
            val screen = ui
            screen.historyEmpty.isVisible = entries.isEmpty() && result.isSuccess
            screen.moreHistory.isVisible = entries.size > 3
            fun render() {
                screen.history.removeAllViews()
                if (result.isFailure) historyRow(null)
                else (if (historyExpanded) entries else entries.take(3)).forEach(::historyRow)
                screen.moreHistory.text = if (historyExpanded) "收起" else "展开全部 ${entries.size} 个目录"
            }
            screen.moreHistory.setOnClickListener {
                historyExpanded = !historyExpanded
                render()
            }
            render()
        }
    }

    private fun historyRow(entry: HistoryEntry?) {
        val owner = requireView()
        val app = requireContext().applicationContext
        val parent = ui.history
        val row = FavoriteRowBinding.inflate(layoutInflater, parent, false)
        row.title.text = entry?.origin?.title ?: "无法读取历史播放目录"
        row.address.text = if (entry == null) "点此重试，或通过管理清除损坏的历史" else {
            val resume = if (entry.positionMs > 0) "  ·  ${Utils.prettyTime((entry.positionMs / 1000).toInt())}" else ""
            "${entry.origin.type.label}  ·  ${entry.index + 1}/${entry.count}$resume  ·  ${entry.name}"
        }
        row.address.maxLines = 2
        row.address.ellipsize = android.text.TextUtils.TruncateAt.END
        fun open(rescan: Boolean) {
            val request = ++generation
            DirectoryHistory.open(app, entry ?: return) loaded@{ result ->
                if (view !== owner || generation != request || dialog?.isShowing == true) return@loaded
                result.onSuccess { openHistory(it, rescan) }
                    .onFailure { toast("无法读取此播放列表，请重新选择目录") }
            }
        }
        fun clear() {
            DirectoryHistory.remove(app, entry) { ok ->
                if (view === owner) {
                    if (!ok) toast("无法删除记录，请重试")
                    refreshHistory()
                }
            }
        }
        if (entry != null && ui.local.isEnabled) row.contentCard.setOnClickListener { open(false) }
        if (entry == null) {
            row.root.isEnabled = false
            row.contentCard.setOnClickListener { refreshHistory() }
        } else row.confirmDelete.setOnClickListener { clear() }
        row.manage.setOnClickListener {
            val menu = MaterialAlertDialogBuilder(requireContext()).setTitle(entry?.origin?.title ?: "历史播放目录")
                .setMessage(if (entry == null) "清除所有无法读取的历史播放目录？" else "仅移除此目录的播放记录，保留视频文件和网络收藏。")
                .setNegativeButton("取消", null)
                .setNeutralButton(if (entry == null) "清除所有历史" else "清除记录") { _, _ -> clear() }
            if (entry != null && ui.local.isEnabled)
                menu.setPositiveButton("重新扫描") { _, _ -> open(true) }
            dialog = menu.show()
        }
        parent.addView(row.root)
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

    private fun playHistory(
        record: DirectoryRecord, rescan: Boolean, share: Share?, save: Boolean = false,
        form: ConnectionForm? = null
    ) {
        val app = requireContext().applicationContext
        val origin = record.origin
        scanDirectory(restoring = !rescan, previous = record,
            saveAfterOpen = if (save) share else null, form = form,
            onFailure = {
                val local = origin.type == DirectoryType.LOCAL
                val message = if (local) "目录权限已失效或视频已移动，请重新选择目录。"
                    else "无法打开上次的视频，请检查网络、登录信息或重新扫描目录。"
                val menu = MaterialAlertDialogBuilder(requireContext()).setTitle("无法恢复播放列表")
                    .setMessage(message).setNegativeButton("关闭", null)
                if (local) menu.setPositiveButton("重新选择") { _, _ ->
                    reselecting = record
                    folderPicker.launch(Uri.parse(origin.address))
                }
                else {
                    menu.setPositiveButton("重新登录") { _, _ ->
                        connect(origin.type == DirectoryType.SMB, share?.takeIf(origin::matches), record, rescan)
                    }
                    if (!rescan) menu.setNeutralButton("重新扫描") { _, _ -> openHistory(record, true) }
                }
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
                        row.contentCard.setOnClickListener { loadFavorite(id, false) }
                    row.confirmDelete.setOnClickListener { removeFavorite(id) }
                    row.manage.setOnClickListener { loadFavorite(id, true) }
                    screen.favorites.addView(row.root)
                }
            }
        }
    }

    private fun removeFavorite(id: String) {
        worker.execute {
            store.delete(id)
            main.post { if (view != null) refreshFavorites() }
        }
    }

    private fun loadFavorite(id: String, edit: Boolean) {
        val request = ++generation
        worker.execute {
            val share = runCatching { store.read(id) }.getOrNull()
            main.post {
                if (request != generation || view == null || dialog?.isShowing == true) return@post
                if (edit || share == null) manage(id, share) else networkBrowser(share)
            }
        }
    }

    private fun manage(id: String, share: Share?) {
        val ctx = requireContext()
        val menu = MaterialAlertDialogBuilder(ctx).setTitle(share?.title ?: "收藏已失效")
            .setMessage("移除收藏会同时删除保存的连接凭据。")
            .setNegativeButton("取消", null)
            .setNeutralButton("移除收藏") { _, _ -> removeFavorite(id) }
        if (share != null && ui.local.isEnabled)
            menu.setPositiveButton("编辑") { _, _ -> connect(share.smb, share) }
        dialog = menu.show()
    }

    private fun connect(
        smb: Boolean, old: Share? = null, history: DirectoryRecord? = null,
        rescan: Boolean = false, error: String? = null
    ) {
        dialog = ConnectionForm(requireContext(), smb, old, history, { generation++ }) { share, save, form ->
            if (history != null) {
                val updated = history.copy(origin = DirectoryOrigin.network(share, history.origin.path))
                playHistory(updated, rescan, share, save, form)
            } else browse(share, share.path, save = save, form = form)
        }.show(error)
    }

    private fun progress(title: String, message: String) {
        dialog = MaterialAlertDialogBuilder(requireContext()).setTitle(title).setMessage(message)
            .setNegativeButton("取消") { _, _ -> generation++ }
            .setOnCancelListener { generation++ }.show()
    }

    private fun scanDirectory(
        restoring: Boolean = false, previous: DirectoryRecord? = null,
        saveAfterOpen: Share? = null, form: ConnectionForm? = null, onFailure: (() -> Unit)? = null,
        browser: RemoteBrowser? = null, scan: (() -> Unit) -> DirectoryQueue.Scan
    ) {
        val ctx = requireContext()
        val app = ctx.applicationContext
        val request = ++generation
        browser?.scanning()
        if (form == null && browser == null) progress(if (restoring) "恢复播放列表" else "扫描视频",
            if (restoring) "正在打开上次的视频…" else "正在读取当前目录和子目录…")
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
                val token = result?.first
                if (browser != null && token == null) {
                    browser.notice(if (result != null && result.third == 0) "目录中没有视频"
                        else "扫描失败，请检查网络和目录权限") { scanDirectory(browser = browser, scan = scan) }
                    return@post
                }
                if (form != null && token == null) {
                    form.failed(if (result != null && result.third == 0) "目录中没有视频"
                        else "无法打开视频，请检查用户名、密码、网络和目录权限")
                    return@post
                }
                dialog?.dismiss()
                dialog = null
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

    private fun networkBrowser(share: Share, initial: List<NetworkSource.Entry>? = null) {
        val app = requireContext().applicationContext
        lateinit var browser: RemoteBrowser
        browser = RemoteBrowser(requireContext(), share, { generation++ },
            open = { path, directory -> browse(share, path, directory, browser = browser) },
            scan = { selected, path ->
                scanDirectory(browser = browser) { check -> DirectoryQueue.network(app, selected, path, check) }
            },
            save = { favorite, done -> saveFavorite(favorite, done) })
        dialog = browser.dialog
        browser.dialog.show()
        if (initial == null) browse(share, share.path, browser = browser)
        else browser.showDirectory(share.path, initial)
    }

    private fun browse(
        share: Share, path: List<String>, directory: Boolean = true, save: Boolean = false,
        form: ConnectionForm? = null, browser: RemoteBrowser? = null
    ) {
        val ctx = requireContext()
        val app = ctx.applicationContext
        val request = ++generation
        browser?.loading(path, if (directory) "正在读取目录…" else "正在打开视频…")
        worker.execute {
            var fd: ParcelFileDescriptor? = null
            var entries = emptyList<NetworkSource.Entry>()
            val failure = runCatching {
                if (directory) {
                    share.open().use { source ->
                        entries = source.list(path).sortedWith(
                            compareByDescending<NetworkSource.Entry> { it.directory }.thenBy { it.name.lowercase() })
                    }
                } else {
                    fd = RemotePlayback.descriptor(app, share, path)
                }
            }.exceptionOrNull()
            main.post {
                if (request != generation || view == null) {
                    fd?.close()
                    return@post
                }
                if (failure != null) {
                    val detail = failure.message.orEmpty()
                    val message = when {
                        "HTTP 401" in detail || "HTTP 403" in detail || "STATUS_LOGON_FAILURE" in detail ||
                            "STATUS_ACCESS_DENIED" in detail -> "登录失败，请检查用户名、密码和目录访问权限"
                        failure is javax.net.ssl.SSLHandshakeException ||
                            failure is javax.net.ssl.SSLPeerUnverifiedException ->
                            "HTTPS 验证失败，请检查服务器证书。局域网 HTTP 服务请明确填写 http://"
                        detail.startsWith("WebDAV ") || detail.startsWith("使用账号") -> detail
                        else -> "读取失败，请检查主机、端口、共享路径、账号密码和网络"
                    }
                    if (form != null) {
                        form.failed(message, failure)
                        return@post
                    }
                    if (browser != null && !browser.hasDirectory) {
                        browser.dialog.dismiss()
                        connect(share.smb, share, error = message)
                    } else browser?.notice(message) { browse(share, path, directory, browser = browser) }
                    return@post
                }
                if (fd != null) {
                    dialog?.dismiss()
                    dialog = null
                    RemotePlayback.launch(ctx, requireNotNull(fd))
                } else if (browser != null) {
                    browser.showDirectory(path, entries)
                } else {
                    dialog?.dismiss()
                    if (save) saveFavorite(share)
                    networkBrowser(share, entries)
                }
            }
        }
    }

    private fun saveFavorite(share: Share, done: ((Boolean) -> Unit)? = null) {
        val favorites = store
        worker.execute {
            val ok = runCatching { favorites.save(share) }.isSuccess
            main.post {
                if (view != null) {
                    done?.invoke(ok)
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
