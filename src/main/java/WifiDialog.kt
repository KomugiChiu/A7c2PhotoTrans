package tw.komugi.alphawifi

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.widget.*
import android.net.InetAddresses

internal fun Activity.connectionDialog(start: (String?, Login?) -> Unit) {
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val margin = (18 * resources.displayMetrics.density).toInt()
        setPadding(margin, margin, margin, margin)
    }
    fun check(title: String) = CheckBox(this).apply {
        text = title
        isChecked = true
        body.addView(this)
    }
    fun field(title: String) = EditText(this).apply {
        hint = title
        isSingleLine = true
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        body.addView(this)
    }
    val ble = check("藍牙配對並加入相機 Wi-Fi")
    val ip = field("已連線 Wi-Fi 的相機 IPv4").apply { visibility = View.GONE }
    ble.setOnCheckedChangeListener { _, checked -> ip.visibility = if (checked) View.GONE else View.VISIBLE }
    val ssh = check("相機已啟用存取驗證（SSH）")
    val user = field("相機使用者名稱")
    val password = field("相機密碼").apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }
    val key = field("機身顯示的 SHA256 指紋")
    val note = TextView(this).apply { text = "憑證僅供本次連線，不儲存。"; body.addView(this) }
    ssh.setOnCheckedChangeListener { _, checked ->
        listOf(user, password, key).forEach { it.visibility = if (checked) View.VISIBLE else View.GONE }
        note.text = if (checked) "憑證僅供本次連線，不儲存。" else "直接連線未加密，僅限自己的私人相機網路。"
    }
    val dialog = AlertDialog.Builder(this).setTitle("Wi-Fi 遙控")
        .setView(ScrollView(this).apply { addView(body) })
        .setNegativeButton("取消", null).setPositiveButton("連線", null).show()
    dialog.setOnDismissListener { password.text.clear() }
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val host = if (ble.isChecked) null else ip.text.toString().trim()
        if (host != null && (!InetAddresses.isNumericAddress(host) || ':' in host)) {
            ip.error = "請輸入相機 IP"
            return@setOnClickListener
        }
        val login = if (ssh.isChecked) {
            val fingerprint = key.text.toString().trim()
            if (!fingerprint.matches(Regex("(SHA256:)?[a-zA-Z0-9+/]{43}=?"))) {
                key.error = "請核對 SHA256 指紋"
                return@setOnClickListener
            }
            if (user.text.isBlank() || password.text.isEmpty()) {
                note.text = "請輸入相機顯示的使用者名稱與密碼"
                return@setOnClickListener
            }
            Login(user.text.toString().trim(), password.text.toString(), fingerprint)
        } else null
        dialog.dismiss()
        start(host, login)
    }
}
