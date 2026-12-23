package kr.sacheck.android

import android.app.AlertDialog
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Toast
import org.json.JSONObject
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.Future
import javax.net.ssl.HttpsURLConnection

/** User-initiated, single cell only. No IP-based location fallback, upload of surveys or key storage. */
internal class CellPositionRequest(private val cell: CellReference) {
    fun uri(key: String): Uri {
        require(cell.tac != null && key.isNotBlank() && key.length <= 256)
        return Uri.parse("https://opencellid.org/cell/get").buildUpon()
            .appendQueryParameter("key", key)
            .appendQueryParameter("radio", cell.rat.name)
            .appendQueryParameter("mcc", cell.mcc.toInt().toString())
            .appendQueryParameter("mnc", cell.mnc.toInt().toString())
            .appendQueryParameter("lac", cell.tac.toString())
            .appendQueryParameter("cellid", cell.id.toString())
            .appendQueryParameter("format", "json").build()
    }

    fun parse(json: String): SitePin? {
        val row = JSONObject(json)
        fun number(name: String) = row.optString(name).toLongOrNull()
        if (row.has("error") || row.has("code") || cell.tac == null ||
            row.optString("radio") != cell.rat.name || number("mcc") != cell.mcc.toLong() ||
            number("mnc") != cell.mnc.toLong() || number("cellid") != cell.id ||
            number("lac") != cell.tac.toLong()) return null
        val tac = number("tac")
        if (row.has("tac") && tac != 0L && tac != cell.tac.toLong()) return null
        val lat = row.optDouble("lat")
        val lon = row.optDouble("lon")
        if (lat !in -85.0..85.0 || lon !in -180.0..180.0 || lat == 0.0 && lon == 0.0 ||
            cell.mcc == "450" && (lat !in 32.0..39.0 || lon !in 124.0..132.0)) return null
        return SitePin(Position(lat, lon, 0, 0), PinSource.ONLINE,
            row.optInt("samples", 0).coerceAtLeast(0), areaMatched = true)
    }

    fun fetch(key: String): SitePin? {
        val api = URL(uri(key).toString()).openConnection() as HttpsURLConnection
        return try {
            api.instanceFollowRedirects = false
            api.useCaches = false
            api.setRequestProperty("Cache-Control", "no-store")
            api.connectTimeout = 8500
            api.readTimeout = 8500
            if (Thread.interrupted()) throw InterruptedException()
            if (api.responseCode != 200) return null
            parse(api.inputStream.use { it.stationText(32 * 1024) })
        } finally { api.disconnect() }
    }
}

internal class TowerOnline(private val screen: MapActivity) {
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var task: Future<*>? = null
    private var prompt: AlertDialog? = null
    private var generation = 0

    private fun notice(message: String) = Toast.makeText(screen, message, Toast.LENGTH_LONG).show()

    fun ask(cell: CellReference, stillCurrent: () -> Boolean, show: (SitePin) -> Unit) {
        if (task?.isDone == false) { notice("이전 조회를 기다려 주세요."); return }
        if (!stillCurrent()) { notice("접속 셀이 바뀌었어요."); return }
        val key = EditText(screen).apply {
            hint = "개인 OpenCellID API 키"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        val desc = "내장 자료는 인터넷 없이 대조할 수 있어요. 직접 조회하면 OpenCellID에 API 키와 아래 셀 정보를 한 번 보내요. IP와 셀 정보로 위치를 추정할 수 있어요.\n\n" +
            "${cell.plmn}  ·  ${cell.rat}  ·  TAC ${cell.tac}\n${cell.idLabel}\n\n" +
            "휴대폰 좌표와 기록은 보내지 않아요. 키와 응답은 파일로 저장하지 않아요. 셀이 바뀌면 다시 보내지 않아요."
        val dialog = AlertDialog.Builder(screen).setTitle("현재 셀을 외부에 조회할까요?")
            .setMessage(desc).setView(key)
            .setNegativeButton("취소", null).setPositiveButton("한 번 조회", null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener { key.text.clear(); prompt = null }
        prompt = dialog
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!stillCurrent()) { dialog.dismiss(); notice("접속 셀이 바뀌어 전송하지 않았어요."); return@setOnClickListener }
            val value = key.text.toString().trim()
            if (value.length !in 1..256 || value.any(Char::isWhitespace)) {
                key.error = "API 키를 확인하세요."
                return@setOnClickListener
            }
            dialog.dismiss()
            val before = ++generation
            notice("현재 셀을 한 번 조회해요.")
            task = executor.submit {
                val result = runCatching { CellPositionRequest(cell).fetch(value) }.getOrNull()
                main.post {
                    if (before != generation || screen.isDestroyed || screen.isFinishing) return@post
                    when {
                        !stillCurrent() -> notice("접속 셀이 바뀌어 지난 결과를 표시하지 않아요.")
                        result != null -> show(result)
                        else -> notice("일치하는 답을 받지 못했어요. 키·한도와 셀 수록 여부를 확인하세요.")
                    }
                }
            }
        }
    }

    fun cancel() {
        generation++
        task?.cancel(true)
        prompt?.dismiss()
        main.removeCallbacksAndMessages(null)
    }

    fun close() { cancel(); executor.shutdownNow() }
}
