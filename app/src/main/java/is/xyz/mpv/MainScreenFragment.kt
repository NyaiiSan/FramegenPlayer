package `is`.xyz.mpv

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import `is`.xyz.mpv.databinding.FragmentMainScreenBinding
import `is`.xyz.mpv.net.NetworkSource
import `is`.xyz.mpv.net.SmbSource
import `is`.xyz.mpv.net.WebDavSource
import `is`.xyz.mpv.preferences.PreferenceActivity
import java.util.concurrent.Executors

class MainScreenFragment : Fragment(R.layout.fragment_main_screen) {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var dialog: AlertDialog? = null
    private var generation = 0
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) startActivity(Intent(requireContext(), MPVActivity::class.java)
            .setAction(Intent.ACTION_VIEW).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ui = FragmentMainScreenBinding.bind(view)
        Utils.handleInsetsAsPadding(view)
        val arch = Elite.available(requireContext())
        ui.device.text = if (arch == null) "此安装包未包含本机的 NPU 型号，请检查构建选项"
            else "骁龙 ${arch.label}   ·   Hexagon ${arch.htp}"
        ui.local.setOnClickListener { picker.launch(arrayOf("video/*")) }
        ui.smb.setOnClickListener { connect(true) }
        ui.webdav.setOnClickListener { connect(false) }
        ui.settings.setOnClickListener { startActivity(Intent(requireContext(), PreferenceActivity::class.java)) }
        listOf(ui.local, ui.smb, ui.webdav).forEach { it.isEnabled = arch != null }
    }

    private fun connect(smb: Boolean) {
        val ctx = requireContext()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        fun input(label: String, type: Int) = EditText(ctx).apply {
            hint = label
            inputType = type
            isSingleLine = true
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            box.addView(this)
        }
        val address = input(if (smb) "smb://主机/共享名" else "https://主机/dav/", android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI)
        val user = input(if (smb) "用户名或 域\\用户名（可选）" else "用户名（可选）", android.text.InputType.TYPE_CLASS_TEXT)
        val password = input("密码（仅本次连接）", android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD)
        dialog = AlertDialog.Builder(ctx)
            .setTitle(if (smb) "连接 SMB 共享" else "连接 WebDAV 目录")
            .setView(android.widget.ScrollView(ctx).apply { addView(box) })
            .setNegativeButton("取消", null)
            .setPositiveButton("浏览") { _, _ ->
                val url = address.text.toString().trim()
                val login = user.text.toString().trim()
                val secret = password.text.toString()
                password.text.clear()
                browse({
                    if (smb) SmbSource(url.replace(" ", "%20"), login, secret)
                    else WebDavSource(url, login, secret)
                }, emptyList(), true)
            }.show()
    }

    private fun browse(connect: () -> NetworkSource, path: List<String>, directory: Boolean) {
        val ctx = requireContext()
        val app = ctx.applicationContext
        val request = ++generation
        dialog = AlertDialog.Builder(ctx).setMessage("正在读取网络存储…")
            .setNegativeButton("取消") { _, _ -> generation++ }
            .setOnCancelListener { generation++ }.show()
        worker.execute {
            var fd: ParcelFileDescriptor? = null
            var entries = emptyList<NetworkSource.Entry>()
            val failure = runCatching {
                val source = connect()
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
                    Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
                } else if (fd != null) {
                    RemotePlayback.launch(ctx, requireNotNull(fd))
                } else {
                    val names = entries.map { if (it.directory) "▸  ${it.name}" else it.name }
                    val builder = AlertDialog.Builder(ctx).setTitle(path.lastOrNull() ?: "网络存储")
                        .setNegativeButton("关闭", null)
                    if (path.isNotEmpty()) builder.setNeutralButton("上一级") { _, _ ->
                        browse(connect, path.dropLast(1), true)
                    }
                    if (names.isEmpty()) builder.setMessage("文件夹为空")
                    else builder.setItems(names.toTypedArray()) { _, index ->
                        val entry = entries[index]
                        browse(connect, path + entry.name, entry.directory)
                    }
                    dialog = builder.show()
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
