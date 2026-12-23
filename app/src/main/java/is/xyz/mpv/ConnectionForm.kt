package `is`.xyz.mpv

import android.content.Context
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import `is`.xyz.mpv.net.RemoteAddress
import `is`.xyz.mpv.net.Share
import java.util.UUID

/** Keep the same controls alive until the first read succeeds or the user cancels. */
internal class ConnectionForm(
    private val ctx: Context, private val smb: Boolean, private val old: Share?,
    private val history: DirectoryRecord?, private val cancel: () -> Unit,
    private val submit: (Share, Boolean, ConnectionForm) -> Unit
) {
    private val pad = (20 * ctx.resources.displayMetrics.density).toInt()
    private val box = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, 0, pad, 0)
    }
    private val scroll = ScrollView(ctx).apply { addView(box) }
    private val fields = mutableListOf<TextInputEditText>()
    private fun input(hint: String, initial: String = "", type: Int = InputType.TYPE_CLASS_TEXT): TextInputEditText {
        val field = TextInputLayout(ctx).apply {
            this.hint = hint
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            setPadding(0, pad / 2, 0, 0)
        }
        val edit = TextInputEditText(field.context).apply {
            isSingleLine = true
            inputType = type
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setText(initial)
        }
        field.addView(edit)
        box.addView(field)
        fields.add(edit)
        return edit
    }

    private val initial = history?.origin?.address ?: old?.url.orEmpty()
    private val parts = if (smb && initial.isNotEmpty()) runCatching { RemoteAddress.splitSmb(initial) }.getOrNull() else null
    private val address = input(if (smb) "服务器地址或主机名" else "WebDAV 主机或目录地址",
        parts?.host ?: initial, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
    private val port = if (smb) input("端口", (parts?.port ?: 445).toString(), InputType.TYPE_CLASS_NUMBER) else null
    private val path = if (smb) input("共享名或路径，例如 Movies/电影", parts?.path.orEmpty(),
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) else null
    private val user = input(if (smb) "用户名或 域\\用户名（可选）" else "用户名（可选）", old?.user.orEmpty())
    private val password = input(if (old?.password.isNullOrEmpty()) "密码" else "密码（地址和账户不变时留空沿用）",
        type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
    private val save = MaterialCheckBox(ctx).apply {
        text = "加入收藏夹，在本机加密保存路径和凭据"
        isChecked = old != null
        box.addView(this)
    }
    private val label = input("收藏名称（可选）", old?.name.orEmpty())
    private val labelField = box.getChildAt(box.childCount - 1)
    private val status = TextView(ctx).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(0, pad / 2, 0, 0)
        box.addView(this)
    }
    private val normalColor = status.currentTextColor
    private var confirm: AlertDialog? = null
    private var retryHttp: String? = null
    private val id = old?.id ?: UUID.randomUUID().toString()
    private lateinit var dialog: AlertDialog

    fun show(error: String? = null): AlertDialog {
        labelField.isVisible = save.isChecked
        save.setOnCheckedChangeListener { _, checked -> labelField.isVisible = checked }
        dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(if (history != null) "登录后恢复播放列表" else if (smb) "连接 SMB 共享" else "连接 WebDAV 目录")
            .setView(scroll)
            .setNegativeButton("取消") { d, _ -> d.cancel() }
            .setPositiveButton(if (history != null) "继续播放" else if (old == null) "浏览" else "验证并保存", null)
            .setOnCancelListener { cancel() }
            .setOnDismissListener {
                confirm?.dismiss()
                password.text?.clear()
            }.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { connect() }
        feedback(error)
        return dialog
    }

    private fun feedback(message: String?, busy: Boolean = false) {
        fields.forEach { it.isEnabled = !busy }
        if (history != null) {
            address.isEnabled = false
            port?.isEnabled = false
            path?.isEnabled = false
        }
        save.isEnabled = !busy && old == null
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = !busy
        status.text = message
        status.isVisible = message != null
        status.setTextColor(if (busy) normalColor else com.google.android.material.color.MaterialColors
            .getColor(status, androidx.appcompat.R.attr.colorError))
        if (message != null) scroll.post { scroll.smoothScrollTo(0, box.height) }
    }

    private fun connect() {
        retryHttp = null
        val text = address.text.toString().trim()
        if (text.isBlank()) return feedback("请输入服务器地址")
        val url = if (history != null) initial else if (smb) {
            val portText = port?.text.toString().trim().ifBlank { "445" }
            if ((portText.toIntOrNull() ?: 0) !in 1..65535) return feedback("端口应为 1 到 65535")
            val sharePath = path?.text.toString()
            if (sharePath.isBlank()) return feedback("请输入共享名，例如 Movies")
            val parsed = runCatching { RemoteAddress.smb(text, portText, sharePath) }
                .getOrElse { return feedback("请检查主机名和共享路径，主机栏无需输入协议或路径") }
            if (parsed == parts) initial else parsed.url()
        } else {
            val parsed = runCatching { RemoteAddress.dav(text) }
                .getOrElse { return feedback("请输入有效的 WebDAV 地址，账号密码请单独填写") }
            retryHttp = parsed.fallback
            if (text == initial) initial else parsed.url
        }
        attempt(url)
    }

    private fun attempt(url: String, retryingHttp: Boolean = false) {
        val login = user.text.toString().trim()
        val unchanged = old?.takeIf { it.url == url && it.user == login }
        val secret = password.text.toString().ifEmpty { unchanged?.password.orEmpty() }
        if (secret.isNotEmpty() && login.isEmpty()) return feedback("请填写用户名")
        val http = !smb && url.startsWith("http:", ignoreCase = true)
        fun start() {
            feedback("正在连接…", true)
            val share = Share(smb, url, login, secret, label.text.toString().trim(), id,
                old?.takeIf { it.url == url }?.path ?: history?.origin?.path.orEmpty(),
                http && (login.isNotEmpty() || "://" !in address.text.toString() || old?.allowLanHttp == true))
            submit(share, save.isChecked, this)
        }
        if (!http || login.isEmpty() || unchanged?.allowLanHttp == true) {
            if (retryingHttp) Toast.makeText(ctx, "HTTPS 连接失败，正在尝试局域网 HTTP 明文连接", Toast.LENGTH_LONG).show()
            return start()
        }
        feedback(null)
        confirm = MaterialAlertDialogBuilder(ctx).setTitle("允许局域网 HTTP 认证？")
            .setMessage("将通过 HTTP 连接 $url。账号、密码和视频会以明文传输，仅在可信网络连接自己的设备。收藏后将记住此选择。")
            .setNegativeButton("取消", null).setPositiveButton("允许连接") { _, _ -> start() }.show()
    }

    fun failed(message: String, error: Throwable? = null) {
        val fallback = retryHttp
        retryHttp = null
        if (fallback != null && error != null && RemoteAddress.canTryHttp(error)) {
            attempt(fallback, retryingHttp = true)
        } else feedback(message)
    }
}
