package `is`.xyz.mpv

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import `is`.xyz.mpv.net.Favorites
import java.util.concurrent.ExecutorService

internal class BackupDialog(
    private val context: Context, private val worker: ExecutorService, private val store: Favorites,
    private val refresh: () -> Unit
) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private lateinit var dialog: AlertDialog
    private lateinit var passwordField: TextInputLayout

    fun show(uri: Uri, restore: Boolean): AlertDialog {
        val padding = (24 * context.resources.displayMetrics.density).toInt()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
        }
        fun field(title: String): TextInputLayout {
            val input = TextInputLayout(context).apply {
                hint = title
                boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
                endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            }
            input.addView(TextInputEditText(input.context).apply {
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                isSaveEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            })
            box.addView(input)
            return input
        }
        passwordField = field("备份密码")
        val password = requireNotNull(passwordField.editText)
        val repeat = if (restore) null else field("再次输入密码").editText
        dialog = MaterialAlertDialogBuilder(context)
            .setTitle(if (restore) "恢复备份" else "加密导出")
            .setMessage(if (restore) "仅恢复自己的备份。相同记录会被覆盖，其他收藏保留。历史按目录合并，优先保留备份中的记录，最多 20 个，本地目录可能需要重新授权。"
                else "备份含已保存的网络密码。请设置至少 8 位的独立密码，遗忘后无法找回。")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton(if (restore) "恢复" else "导出", null)
            .setOnDismissListener {
                password.text?.clear()
                repeat?.text?.clear()
            }.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (password.length() < 8) {
                passwordField.error = "请输入至少 8 位密码"
            } else if (repeat != null && !password.text.contentEquals(repeat.text)) {
                passwordField.error = "两次输入的密码不同"
            } else {
                val secret = CharArray(password.length()) { password.text[it] }
                passwordField.error = null
                passwordField.helperText = "正在处理，请稍候…"
                dialog.setCancelable(false)
                box.isEnabled = false
                for (i in 0 until box.childCount) box.getChildAt(i).isEnabled = false
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                if (restore) importBackup(uri, secret) else export(uri, secret)
            }
        }
        return dialog
    }

    private fun finish(message: String, success: Boolean) {
        refresh()
        if (!dialog.isShowing) return
        if (success) {
            dialog.dismiss()
            Toast.makeText(app, message, Toast.LENGTH_LONG).show()
        } else {
            dialog.setCancelable(true)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
            val box = passwordField.parent as LinearLayout
            box.isEnabled = true
            for (i in 0 until box.childCount) box.getChildAt(i).isEnabled = true
            passwordField.helperText = null
            passwordField.error = message
        }
    }

    private fun export(uri: Uri, password: CharArray) {
        DirectoryHistory.export(app) snapshot@{ result ->
            if (worker.isShutdown) {
                password.fill('\u0000')
                return@snapshot
            }
            worker.execute {
                val ok = runCatching {
                    val data = LibraryBackup(store.ids().map(store::read), result.getOrThrow())
                    val bytes = data.encode(password)
                    requireNotNull(app.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                }.isSuccess
                password.fill('\u0000')
                main.post { finish(if (ok) "已导出加密备份" else "导出失败，请检查保存位置和记录是否可读", ok) }
            }
        }
    }

    private fun importBackup(uri: Uri, password: CharArray) {
        worker.execute {
            val data = runCatching {
                requireNotNull(app.contentResolver.openInputStream(uri)).use { LibraryBackup.decode(it, password) }
            }.getOrNull()
            password.fill('\u0000')
            if (data == null) {
                main.post { finish("密码不正确或备份文件无效", false) }
                return@execute
            }
            // Authenticate and validate the entire archive before replacing any record.
            val saved = runCatching { data.favorites.forEach(store::save) }.isSuccess
            val done = { ok: Boolean ->
                finish(if (ok) "已恢复 ${data.favorites.size} 个收藏" + if (data.history.isNotEmpty()) "和 ${data.history.size} 个历史目录" else ""
                    else "部分记录可能未恢复，请检查存储空间后重试", ok)
            }
            if (saved && data.history.isNotEmpty()) DirectoryHistory.restoreBackup(app, data.history, done)
            else main.post { done(saved) }
        }
    }
}
