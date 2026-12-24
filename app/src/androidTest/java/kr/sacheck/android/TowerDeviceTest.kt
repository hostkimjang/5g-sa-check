package kr.sacheck.android

import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class TowerDeviceTest {
    private val runner get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = runner.targetContext
    private val sim = Line(7, "SIM 1 · KT")
    // Public catalog record and a synthetic observer, independent of any installed SIM.
    private val public = requireNotNull(CellReference.from(Rat.LTE, "450", "08", 4915459, 42, 123))
    private val observer = Position(37.5667, 126.9911, 7, 0)

    @Test fun packagedIndexMapsThroughTheApkAndDisambiguatesTac() {
        val db = TowerDirectory(ctx)
        val obs = Observation(sim, 10000, Signal(Mode.LTE, "B3", "ABCDEF000001", 1550), null, observer)
        val q = TowerQuery(obs, true, public)
        val result = requireNotNull(db.find(q).pin)
        assertTrue(result.areaMatched)
        assertEquals(PinSource.DATABASE, result.source)
        assertEquals(37.562, result.point.lat, .0000001)
        assertEquals(126.9858, result.point.lon, .0000001)
        assertEquals(24, result.samples)
        assertFalse(result.isMls)
        val other = CellReference.from(Rat.LTE, "450", "08", public.id, 586, 5)
        assertTrue(requireNotNull(db.find(q.copy(reference = other)).pin).isMls)
        val ambiguous = CellReference.from(Rat.LTE, "450", "08", public.id, Int.MAX_VALUE, 5)
        assertNull(db.find(q.copy(reference = ambiguous)).pin)
        val nr = requireNotNull(CellReference.from(Rat.NR, "450", "05", 21_627_289_623, 11_844_976, 504))
        val nrObs = obs.copy(signal = Signal(Mode.SA, "n78", "ABCDEF000002", 630000), point = null)
        val gnb = requireNotNull(db.find(TowerQuery(nrObs, true, nr)).pin)
        assertTrue(gnb.areaMatched)
        assertEquals(36.6118, gnb.point.lat, .0000001)
    }

    @Test fun oneTimeQueryOnlySendsDocumentedCellFieldsAndValidatesTheResponse() {
        val nr = requireNotNull(CellReference.from(Rat.NR, "450", "08", 34359738881L, 150000, 123))
        val request = CellPositionRequest(nr)
        val uri = request.uri("fixture/+?#")
        assertEquals("https", uri.scheme)
        assertEquals("opencellid.org", uri.host)
        assertEquals("/cell/get", uri.path)
        assertEquals(setOf("radio", "mcc", "mnc", "lac", "cellid", "format", "key"), uri.queryParameterNames)
        assertEquals(nr.id.toString(), uri.getQueryParameter("cellid"))
        assertEquals("fixture/+?#", uri.getQueryParameter("key"))
        val json = """{"radio":"NR","mcc":450,"mnc":8,"cellid":34359738881,"lac":150000,"lat":37.5,"lon":127,"samples":3}"""
        assertEquals(PinSource.ONLINE, request.parse(json)?.source)
        for (bad in listOf(json.replace("NR", "LTE"), json.replace("450", "440"),
            json.replace("150000", "150001"), json.replace("34359738881", "513"),
            json.replace("37.5", "0"), json.replace("127", "35"), json.replace("8,", "9,"),
            json.replace("\"lac\"", "\"tac\":1,\"lac\""), json.replace("\"lac\"", "\"tac\":null,\"lac\""),
            """{"error":"missing"}""")) {
            assertNull(request.parse(bad))
        }
        assertNull(CellPositionRequest(public).parse(json))
    }

    @Test fun servingMapFollowsHandover() {
        // Preview touches only an explicitly designated, stopped, disposable emulator.
        if (InstrumentationRegistry.getArguments().getString("previewTower") != "true") return
        check(Build.HARDWARE == "ranchu" || Build.MODEL.contains("sdk"))
        val live = MonitorService::class.java.getDeclaredField("live").apply { isAccessible = true }
        val old = MonitorService.live
        val prefs = Options(ctx)
        val level = prefs.recording
        check(!old.running && !prefs.monitoring)
        fun publish(cell: CellReference, code: String) {
            val measure = RadioMeasure(SystemClock.elapsedRealtime(), -79, 9)
            val bands = BandReading(true, "B3", code, 1550, measure, cell)
            val snapshot = Live(Reading(sim, Mode.LTE, Route.MOBILE, band = bands), running = true,
                bandSession = true, locationActive = true, locationReady = true, fix = observer, fixAt = measure.at)
            runner.runOnMainSync { live.set(null, snapshot) }
        }
        var active: MapActivity? = null
        fun labels(view: View): List<String> = when (view) {
            is TextView -> listOf(view.text.toString())
            is ViewGroup -> (0 until view.childCount).flatMap { labels(view.getChildAt(it)) }
            else -> emptyList()
        }
        fun until(text: String): List<String> {
            repeat(50) {
                var items = listOf<String>()
                runner.runOnMainSync { items = labels(requireNotNull(active).window.decorView) }
                if (items.any { it.contains(text) }) return items
                SystemClock.sleep(200)
            }
            error("Missing serving map label: $text")
        }
        fun capture(name: String) {
            SystemClock.sleep(2200)
            val image = requireNotNull(runner.uiAutomation.takeScreenshot())
            ctx.cacheDir.resolve(name).outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            image.recycle()
        }
        fun choose(title: String) {
            fun target(view: View): TextView? = when (view) {
                is TextView -> view.takeIf { it.text.toString() == title }
                is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { target(view.getChildAt(it)) }
                else -> null
            }
            runner.runOnMainSync {
                val label = requireNotNull(target(requireNotNull(active).window.decorView)) { title }
                val button = if (label.isClickable) label else label.parent as View
                check(button.performClick()) { title }
            }
        }
        fun closeMap() {
            runner.runOnMainSync { active?.finish() }
            runner.waitForIdleSync()
            active = null
        }
        fun showHistory(time: Long, tower: Boolean) {
            active = runner.startActivitySync(Intent(ctx, MapActivity::class.java)
                .putExtra("start", time).putExtra("end", time).putExtra("focus", time)
                .putExtra("tower", tower).putExtra("filter", sim.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MapActivity
        }
        try {
            prefs.recording = Recording.SURVEY
            publish(public, "ABCDEF000001")
            active = runner.startActivitySync(Intent(ctx, MapActivity::class.java)
                .putExtra("serving", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MapActivity
            val first = until("셀 ID 일치")
            assertTrue(first.any { it.contains("37.56200, 126.98580") })
            assertTrue(first.any { it.contains("703m") })
            capture("tower-live.png")
            publish(requireNotNull(CellReference.from(Rat.LTE, "450", "08", 268435001, 61000, 321)), "ABCDEF000002")
            val next = until("LTE 거리 단서")
            assertTrue(next.none { it.contains("37.56200") || it.contains("4915459") })
            assertTrue(next.any { it.contains("703m") })
            capture("tower-range.png")
            withNrPath { data, sample ->
                val report = RadioMeasure(SystemClock.elapsedRealtime(), sample.dbm, null, quality = sample.quality)
                val bands = BandReading(true, "n78", data.key.cell, data.key.channel, report, data.ref)
                val state = Live(Reading(sim, Mode.SA, Route.MOBILE, band = bands), running = true,
                    bandSession = true, locationActive = true, locationReady = true, fix = sample.point, fixAt = report.at)
                runner.runOnMainSync { live.set(null, state) }
                val labels = until("신호 세기 기반 추정")
                assertTrue(labels.any { it.contains("같은 셀 10곳") })
                assertTrue(labels.any { it.contains("NCI 34359738881") })
                assertTrue(labels.any { it.contains("RSRQ -11 dB") && it.contains("SINR 14 dB") })
                assertTrue(labels.none { it.contains("LTE TA") || it.contains("703m") })
                capture("tower-nr.png")
                runner.runOnMainSync { live.set(null, old) }
                val offline = until("실시간 감지가 꺼졌어요")
                assertTrue(offline.none { it.contains("NCI") || it.contains("268435001") })
                closeMap()
                showHistory(sample.wall, true)
                val oldNr = until("관측 당시 저장")
                assertTrue(oldNr.any { it.contains("신호 세기 기반 추정") })
                assertTrue(oldNr.none { it.contains("NCI") || it.contains("직접 조회") })
                capture("tower-nr-saved.png")
                closeMap()
            }
            withHistoricSample { time ->
                showHistory(time, false)
                until("셀별 추정 결과 보기")
                choose("셀 신호")
                val sample = until("셀 코드 일치")
                assertTrue(sample.any { it.contains("LTE TA 9") })
                capture("tower-signal.png")
                choose("기지국")
                val past = until("37.56209, 126.98597")
                assertTrue(past.none { it.contains("직접 조회") || it.contains("ECI ") })
                capture("tower-history.png")
                choose("전환 기록")
                assertTrue(until("셀별 추정 결과 보기").none { it.contains("셀 코드 일치") })
                closeMap()
            }
            withHistoricSample(recorded = true) { time ->
                showHistory(time, true)
                val original = until("관측 당시 저장")
                assertTrue(original.any { it.contains("37.56200, 126.98580") })
                assertTrue(original.none { it.contains("직접 조회") || it.contains("ECI ") })
                capture("tower-saved.png")
                choose("현재 자료로 다시 계산")
                val results = until("관측 당시 결과 보기")
                assertTrue(results.any { it.contains("기지국 후보 2곳") })
                assertTrue(results.none { it.contains("TAC 일치") })
                capture("tower-options.png")
                choose("관측 당시 결과 보기")
                assertTrue(until("관측 당시 저장").any { it.contains("37.56200, 126.98580") })
                closeMap()
            }
        } finally {
            runner.runOnMainSync { active?.finish(); live.set(null, old) }
            prefs.recording = level
        }
    }

    private fun withNrPath(block: (TrialNrPath, SurveySample) -> Unit) {
        val db = Journal.get(ctx).writableDatabase
        val path = TrialNrPath(sim, observer)
        val start = System.currentTimeMillis() - 140_000
        val where = "sub=? AND cell=?"
        val args = arrayOf(sim.id.toString(), path.key.cell)
        val tables = listOf("survey", "observations")
        for (table in tables) check(db.rawQuery("SELECT 1 FROM $table WHERE $where", args).use { !it.moveToFirst() })
        try {
            block(path, path.record(Journal.get(ctx), db, start))
        } finally {
            for (table in tables) db.delete(table, where, args)
        }
    }

    private fun withHistoricSample(recorded: Boolean = false, block: (Long) -> Unit) {
        val time = System.currentTimeMillis() - 500
        val settings = ctx.getSharedPreferences("cell_aliases", 0)
        val existing = settings.getString("seed", null)
        val seed = existing?.let { Base64.decode(it, Base64.NO_WRAP) } ?: ByteArray(32) { it.toByte() }
        val alias = requireNotNull(CellAliases(seed).label(Rat.LTE, "450", "08", if (recorded) public.id else 4915456L))
        val signal = Signal(Mode.LTE, "B3", alias, 1550)
        val db = Journal.get(ctx).writableDatabase
        val args = arrayOf(sim.id.toString(), time.toString(), alias)
        val where = "sub=? AND at=? AND cell=?"
        val tables = listOf("survey", "observations")
        for (table in tables) {
            check(db.rawQuery("SELECT 1 FROM $table WHERE $where", args).use { !it.moveToFirst() })
        }
        try {
            if (existing == null) settings.edit().putString("seed", Base64.encodeToString(seed, Base64.NO_WRAP)).apply()
            val visit = Observation(sim, time, signal, null, observer)
            val sample = requireNotNull(SurveyKey.from(sim, signal)) to SurveySample(observer, time, -79, 9)
            if (recorded) {
                val band = BandReading(true, "B3", alias, 1550, RadioMeasure(1000, -79, 9), public)
                Journal.get(ctx).recordLocations(db, Reading(sim, Mode.LTE, band = band),
                    Recording.SURVEY, 1000, visit, sample)
            } else {
                ObservationStore.insert(db, visit)
                SurveyStore.insert(db, sample.first, sample.second)
            }
            block(time)
        } finally {
            for (table in tables) db.delete(table, where, args)
            if (existing == null) settings.edit().remove("seed").apply()
        }
    }
}
