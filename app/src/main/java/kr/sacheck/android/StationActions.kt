package kr.sacheck.android

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.InputFilter
import android.text.InputType
import android.util.Base64
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Toast
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.roundToInt

internal class StationActions(private val screen: MapActivity, private val refresh: () -> Unit) {
    companion object { const val CSV = 105 }
    private val worker = Executors.newSingleThreadExecutor()
    private var work: Future<*>? = null
    private var dialog: AlertDialog? = null
    private val ended get() = screen.isFinishing || screen.isDestroyed
    private val journal get() = Journal.get(screen)

    fun close() {
        work?.cancel(true)
        worker.shutdownNow()
        dialog?.dismiss()
        dialog = null
    }

    private fun note(message: String) {
        if (!ended) Toast.makeText(screen, message, Toast.LENGTH_LONG).show()
    }

    private fun ask(title: String, message: String, button: String, yes: () -> Unit) {
        dialog = AlertDialog.Builder(screen).setTitle(title).setMessage(message)
            .setNegativeButton("취소", null).setPositiveButton(button) { _, _ -> yes() }.show()
    }

    fun menu(custom: Int) {
        val actions = mutableListOf<Pair<String, () -> Unit>>(
            "CSV 파일 가져오기" to ::pickCsv,
            "전파누리 공원 조회 · 승인키 필요" to ::search,
            "지도에 직접 표시하는 법" to { note("무선국 탭에서 표시할 위치를 길게 누르세요. 관측점 또는 추정 중심에서 2km 이내만 표시할 수 있어요.") },
            "기본 자료 출처 보기" to ::sources
        )
        if (custom > 0) actions.add("추가 자료 ${custom}건 전체 삭제" to {
            ask("추가한 무선국을 삭제할까요?", "직접 표시한 좌표, CSV·전파누리 자료와 그 파일에서 가져온 과거 기지국 추정을 지워요. 기본 공원 자료와 휴대폰 측정 지점은 유지해요.", "삭제") {
                journal.deleteStations { ok ->
                    if (!ended) {
                        if (ok) refresh() else note("추가 자료를 삭제하지 못했어요.")
                    }
                }
            }
        })
        dialog = AlertDialog.Builder(screen).setTitle("무선국 자료 관리")
            .setItems(actions.map { it.first }.toTypedArray()) { _, i -> actions[i].second() }
            .setNegativeButton("닫기", null).show()
    }

    private fun sources() {
        val links = listOf("15133028", "15133036", "15133040")
        dialog = AlertDialog.Builder(screen).setTitle("한국방송통신전파진흥원")
            .setItems(arrayOf("국립공원 · 공공데이터포털 ↗", "도립공원 · 공공데이터포털 ↗", "군립공원 · 공공데이터포털 ↗")) { _, i ->
                val page = Uri.parse("https://www.data.go.kr/data/${links[i]}/fileData.do")
                runCatching { screen.startActivity(Intent(Intent.ACTION_VIEW, page)) }.onFailure { note("브라우저를 열 수 없어요.") }
            }.setNegativeButton("닫기", null).show()
    }

    fun pin(p: Position, visit: Observation, area: Candidate?) {
        val type = visit.signal.siteMask
        if (type == 0) return note("4G 또는 5G를 확인할 수 있는 기록을 선택해 주세요.")
        val from = requireNotNull(visit.point)
        val center = area?.center?.coordinates() ?: from
        if (minOf(p.distanceFrom(from), p.distanceFrom(center)) > NEARBY_METRES ||
            p.lat !in 32.0..39.0 || p.lon !in 124.0..132.0)
            return note("국내 관측점이나 추정 중심의 2km 안에서 선택해 주세요.")
        val pin = Station((p.lat * 1e6).roundToInt(), (p.lon * 1e6).roundToInt(), type, "직접 표시한 위치", SiteSource.PIN)
        ask("${pin.service} 무선국으로 표시할까요?", "${pin.coordinate}\n\n선택한 망 종류로 참고 좌표를 30일간 기기에 저장해요. 셀 ID와 자동으로 연결하지 않아요.", "표시") {
            save(listOf(pin))
        }
    }

    @Suppress("DEPRECATION")
    private fun pickCsv() {
        ask("무선국 CSV 가져오기", "UTF-8 파일의 첫 줄에 lat,lon,service를 넣으세요. 위도와 경도는 국내 WGS84 좌표, 망은 4G 또는 5G를 써요.\n\n선택 열은 operator,frequency_hz,mcc,mnc,cell_id예요. 셀 ID가 있으면 기기에서 코드로 바꿔 비교합니다. 원래 ID와 망 번호는 저장하지 않아요.\n\n최대 4MB, 2만 행까지 읽어요. 확인한 뒤 기기에 30일간 보관해요.", "파일 선택") {
            val select = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/*", "application/csv", "application/vnd.ms-excel", "application/octet-stream"))
            }
            runCatching { screen.startActivityForResult(select, CSV) }.onFailure { note("파일 선택기를 열지 못했어요.") }
        }
    }

    fun importCsv(uri: Uri) {
        if (uri.scheme != "content") return note("이 파일 위치를 읽을 수 없어요.")
        load("CSV", "UTF-8 파일 형식과 열 이름을 확인해 주세요.") {
            val data = screen.contentResolver.openInputStream(uri)?.use { it.stationText(4 * 1024 * 1024) }
                ?: throw StationInputError("이 파일을 읽지 못했어요.")
            val seed = screen.getSharedPreferences("cell_aliases", Context.MODE_PRIVATE).getString("seed", null)
            readStations(data, seed?.let { CellAliases(Base64.decode(it, Base64.NO_WRAP)) })
        }
    }

    private fun search() = with(screen) {
        val form = col().apply { pad(22, 12) }
        fun option(label: String, values: List<String>): Spinner {
            form.label(label, 13, muted, 600, 10)
            return form.put(Spinner(screen).apply {
                contentDescription = label
                adapter = ArrayAdapter(screen, android.R.layout.simple_spinner_dropdown_item, values)
                minimumHeight = 48.dp
            })
        }
        val type = option("공원 구분", listOf("국립공원", "도립공원", "군립공원"))
        val park = form.put(EditText(screen).apply {
            hint = "공원 이름 (예시 지리산)"
            setSingleLine()
            filters = arrayOf(InputFilter.LengthFilter(24))
        })
        val operators = listOf(Operator.KT, Operator.SK, Operator.LG, Operator.ALL)
        val op = option("통신사", listOf("KT", "SKT", "LG U+", "전체"))
        val rat = option("통신 세대", listOf("5G", "4G"))
        val secret = form.put(EditText(screen).apply {
            hint = "전파누리 승인키"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            filters = arrayOf(InputFilter.LengthFilter(256))
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
        }, top = 8)
        form.label("조회하면 전파누리에 승인키와 입력한 검색 조건, IP 주소가 전달돼요. 관측 좌표와 셀 코드는 보내지 않아요. 키는 앱에 저장하지 않아요.", 13, muted, top = 9)
        form.label("전파누리 인증키 안내 ↗", 14, accent, 650, 7).apply {
            pad(0, 12)
            tap {
                val page = Uri.parse("https://spectrummap.kr/uss/olh/faq/FaqListInqire.do?gubun=1&menuNo=60202")
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, page)) }.onFailure { note("브라우저를 열 수 없어요.") }
            }
        }
        val prompt = AlertDialog.Builder(screen).setTitle("전파누리 공원 조회")
            .setView(ScrollView(screen).apply { addView(form) })
            .setNegativeButton("취소", null).setPositiveButton("조회", null).create()
        prompt.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        prompt.setOnDismissListener { secret.text.clear() }
        dialog = prompt
        prompt.show()
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = park.text.toString().trim().removeSuffix(type.selectedItem.toString()).trim()
            if (!name.matches(Regex("[가-힣]{1,18}"))) {
                park.error = "공원 이름을 한글로 입력하세요."
                return@setOnClickListener
            }
            val key = secret.text.toString().trim()
            if (key.isEmpty()) {
                secret.error = "승인키를 입력하세요."
                return@setOnClickListener
            }
            val query = ParkQuery(type.selectedItemPosition + 1, name, operators[op.selectedItemPosition],
                if (rat.selectedItemPosition == 0) 2 else 1)
            prompt.dismiss()
            load("전파누리 ${query.title}", "전파누리 응답을 읽지 못했어요. 네트워크와 조회 조건을 확인하세요.") {
                query.fetch(key)
            }
        }
    }

    private fun load(title: String, failure: String, read: () -> List<Station>) {
        if (ended) return
        val progress = AlertDialog.Builder(screen).setTitle(title).setMessage("무선국 자료를 확인하고 있어요.")
            .setNegativeButton("취소") { _, _ -> work?.cancel(true) }
            .setOnCancelListener { work?.cancel(true) }.show()
        dialog = progress
        work = worker.submit {
            val result = runCatching(read)
            screen.runOnUiThread {
                if (ended || !progress.isShowing || dialog !== progress) return@runOnUiThread
                progress.dismiss()
                val sites = result.getOrElse {
                    note((it as? StationInputError)?.detail ?: failure)
                    return@runOnUiThread
                }
                if (sites.isEmpty()) return@runOnUiThread note("검색 결과가 없어요.")
                val count = sites.count { it.cell.isNotEmpty() }
                val codes = if (count == 0) "셀 ID가 없어 좌표만 비교해요." else "${count}건은 전체 셀 코드로 비교할 수 있어요."
                ask("$title 자료를 추가할까요?", "${sites.size}건을 30일간 기기에 저장해요. $codes\n\n선택한 망과 일치하는 주변 좌표만 지도에 표시합니다.", "추가") {
                    save(sites)
                }
            }
        }
    }

    private fun save(sites: List<Station>) {
        journal.addStations(sites) { count ->
            if (!ended) {
                if (count == null) note("저장하지 못했어요. 추가 자료는 최대 2만 건까지 보관해요.")
                else {
                    note("${count}건 추가 · ${sites.size - count}건 갱신")
                    refresh()
                }
            }
        }
    }
}
