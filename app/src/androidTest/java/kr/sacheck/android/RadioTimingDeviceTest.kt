package kr.sacheck.android

import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.os.Build
import android.os.IInterface
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RadioTimingDeviceTest {
    private val runner get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = runner.targetContext

    /** Passive listener. The host must simulate a data loss on a disposable AVD.
     * The test process never toggles a setting or issues a radio command. */
    @Test fun emulatorReportsBothDataEdgesForTheWatchedLine() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("observeData") == "true")
        check(Build.HARDWARE == "ranchu" && ctx.canReadPhone() &&
            !MonitorService.live.running && !Options(ctx).monitoring)
        val ready = ctx.cacheDir.resolve("waiting-for-data-test")
        val initial = CountDownLatch(1)
        val down = CountDownLatch(1)
        val up = CountDownLatch(1)
        var target = -1
        lateinit var radio: Radio
        runner.runOnMainSync {
            radio = Radio(ctx, {}, { id, online ->
                if (id == target) when {
                    online && down.count == 0L -> up.countDown()
                    online -> initial.countDown()
                    initial.count == 0L -> down.countDown()
                }
            }) {}
        }
        try {
            runner.runOnMainSync {
                radio.start()
                target = radio.sample().line.id
            }
            assertTrue(target >= 0)
            assertTrue("initial DATA_CONNECTED", initial.await(6, TimeUnit.SECONDS))
            val slot = requireNotNull(ctx.simPlan(target)).target
            fun verifySlot(expected: PeerData) {
                val start = SystemClock.elapsedRealtime()
                val changes = mutableListOf<Pair<Long, PeerData?>>()
                do {
                    val state = ctx.dataForSlot(slot)
                    if (changes.lastOrNull()?.second != state || changes.isEmpty())
                        changes.add((SystemClock.elapsedRealtime() - start) to state)
                    if (state == expected) break
                    SystemClock.sleep(50)
                } while (SystemClock.elapsedRealtime() - start < 1800)
                // The state getter may briefly lag the callback. Require convergence
                // during the same host-controlled state, before the next edge.
                assertEquals("after $expected callback, slot data $changes", expected, changes.last().second)
            }
            verifySlot(PeerData.CONNECTED)
            assertNull(ctx.dataForSlot(slot.copy(slot = slot.slot + 1)))
            check(ready.createNewFile())
            assertTrue("DATA_DISCONNECTED", down.await(20, TimeUnit.SECONDS))
            verifySlot(PeerData.DISCONNECTED)
            assertTrue("DATA_CONNECTED after recovery", up.await(20, TimeUnit.SECONDS))
            verifySlot(PeerData.CONNECTED)
        } finally {
            ready.delete()
            runner.runOnMainSync { radio.close() }
        }
    }

    @Test fun guardTimingCanCrossBinderWithoutRequestingPower() {
        var received: RadioTimes? = null
        val guard = object : IRadioGuard.Stub() {
            // Use the actual generated proxy and Parcel, even in this test process.
            override fun queryLocalInterface(descriptor: String): IInterface? = null
            override fun allowOff(): Boolean = error("Timing must not request power")
            override fun onRadioTiming(request: Long, detached: Long, online: Long) {
                received = RadioTimes(request, detached, online)
            }
        }
        val binder = IRadioGuard.Stub.asInterface(guard.asBinder())
        assertNotSame(guard, binder)
        val origin = 4_300_000_000L
        binder.onRadioTiming(origin, origin + 10_000, origin + 13_500)
        assertEquals(RadioTimes(origin, origin + 10_000, origin + 13_500), received)
    }

    private fun labels(view: View): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { labels(view.getChildAt(it)) }
        else -> emptyList()
    }

    @Test fun timedAndLegacyEventsShareTheSameJournalQuery() {
        SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?).use { db ->
            Journal.get(ctx).onCreate(db)
            val timing = RadioTiming(2300, 3500, 4800, 750, listOf(PeerReading(1, 1100, PeerData.OTHER)))
            val legacy = Event(EventType.RADIO_TOGGLED, Mode.LTE, 6900, "망 재등록 확인")
            val guarded = legacy.copy(type = EventType.RADIO_PEER_LOSS, note = "보조 SIM 확인 필요")
            val events = listOf(legacy, guarded.withRadioTiming(timing))
            events.forEachIndexed { index, event ->
                db.execSQL("INSERT INTO events VALUES (?,?,?,?,?,?,?)", arrayOf<Any>(
                    7, "모의 회선", index + 1, event.type.name, event.mode.name, event.duration, event.note))
            }
            val stats = Stats(0L, 3L, 7)
            db.rawQuery(Journal.EVENTS_IN_RANGE, arrayOf("0", "3")).use { rows ->
                while (rows.moveToNext()) {
                    val type = EventType.valueOf(rows.getString(3))
                    val event = Event(type, Mode.valueOf(rows.getString(4)), rows.getLong(5), rows.getString(6))
                    stats.add(Record(Line(rows.getInt(0), rows.getString(1)), rows.getLong(2), event))
                }
            }
            assertEquals(events.reversed(), stats.recent.map { it.event })
            assertEquals("보조 SIM 확인 필요", stats.latestRadio?.event?.description())
            assertEquals(timing.gapMs, stats.meanRadioGap)
            assertEquals(1, stats.gapCount)
            assertEquals(1, stats.peerAlerts)
            assertEquals(0, stats.afterRadio)
        }
    }

    @Test fun restartCardSeparatesTheOutageFromTheTwoPowerPhases() {
        val line = Line(7, "SIM 1 · 모의 회선")
        val wall = System.currentTimeMillis()
        val stats = Stats(wall - 60_000, wall, null)
        val success = Event(EventType.RADIO_TOGGLED, Mode.LTE, 15_000, "망 재등록")
        val measured = success.withRadioTiming(RadioTiming(10_000, 3500, 11_900, 1400,
            listOf(PeerReading(1, 9200, PeerData.CONNECTED))))
        val preview = InstrumentationRegistry.getArguments().getString("previewRadio") == "true"
        if (preview) check((Build.HARDWARE == "ranchu" || Build.MODEL.contains("sdk")) &&
            !MonitorService.live.running && !Options(ctx).monitoring)
        val screen = runner.startActivitySync(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            runner.runOnMainSync {
                val panel = screen.col()
                screen.radioTimingCard(panel, stats)
                assertEquals(0, panel.childCount)
                stats.add(Record(line, wall, Event(EventType.RADIO_SA, Mode.SA, 0, "자동")))
                stats.add(Record(line, wall - 1_000, measured))
                stats.add(Record(line, wall - 16_000, Event(EventType.AUTO, Mode.LTE, note = Step.SECOND.name)))
                stats.add(Record(line, wall - 60_000, Event(EventType.MODE, Mode.LTE)))
                stats.add(Segment(line, Mode.SA, wall - 1_000, wall, "n78"))
                stats.add(Segment(line, Mode.LTE, wall - 60_000, wall - 16_000, "B3"))
                screen.radioTimingCard(panel, stats)
                screen.history(panel, stats.recent, "최근 기록")
                val texts = labels(panel).map { it.text.toString() }
                assertTrue(texts.containsAll(listOf("13.5초", "10.0초", "3.5초")))
                assertEquals(2, texts.count { it.contains("데이터 연결 공백 약 11.9초") })
                assertTrue(texts.containsAll(listOf("1.4초", "8.6초", "3.3초", "지연 진단")))
                assertTrue(texts.any { it.contains("보조 SIM 2") && it.contains("9.2초") })
                assertTrue(texts.none { it.contains("radio1|") || it.contains("radio2|") })
                stats.add(Record(line, wall - 55_000, success.withRadioTiming(RadioTiming(1500, 2800, null))))
                val repeated = screen.col()
                screen.radioTimingCard(repeated, stats)
                assertTrue(labels(repeated).any { it.text == "2회 중 1회" })
                assertEquals(1, stats.gapCount)
                val noEdges = Stats(0, 1, null)
                noEdges.add(Record(line, 1, success.withRadioTiming(RadioTiming(500, 2300, null))))
                val other = screen.col()
                screen.radioTimingCard(other, noEdges)
                assertTrue(labels(other).any { it.text == "데이터 연결 공백 미측정" })
                if (preview) screen.go(1)
            }
            if (preview) {
                // In-memory demo only. No rows are written to the phone's history.
                val deadline = SystemClock.elapsedRealtime() + 5000
                var ready = false
                while (!ready && SystemClock.elapsedRealtime() < deadline) {
                    runner.runOnMainSync { ready = !screen.loading }
                    if (!ready) SystemClock.sleep(100)
                }
                check(ready)
                runner.runOnMainSync {
                    screen.stats = stats
                    screen.render()
                }
                runner.waitForIdleSync()
                runner.runOnMainSync {
                    val title = labels(screen.window.decorView).first { it.text == "무선 재시작 시간" }
                    var parent = title.parent
                    while (parent !is ScrollView) parent = parent.parent
                    val xy = IntArray(2)
                    title.getLocationInWindow(xy)
                    parent.scrollBy(0, xy[1] - (48 * screen.resources.displayMetrics.density).toInt())
                }
                SystemClock.sleep(650)
                val screenshot = requireNotNull(runner.uiAutomation.takeScreenshot())
                ctx.cacheDir.resolve("radio-timing.png").outputStream().use {
                    check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                screenshot.recycle()
            }
        } finally {
            runner.runOnMainSync { screen.finish() }
        }
    }
}
