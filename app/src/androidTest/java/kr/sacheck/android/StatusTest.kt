package kr.sacheck.android

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import android.telephony.TelephonyManager
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class StatusTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun homeAndStatsRenderOneCombinedRowEvenWithOnlyOneDisplayMode() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val screen = runner.startActivitySync(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            runner.runOnMainSync {
                fun labels(view: View): List<String> = when (view) {
                    is TextView -> listOf(view.text.toString())
                    is ViewGroup -> (0 until view.childCount).flatMap { labels(view.getChildAt(it)) }
                    else -> emptyList()
                }
                val sim = Line(1, "SIM 1")
                for (split in listOf(1, 4, 10)) {
                    val s = Stats(0, 10 * MINUTE, null)
                    s.add(Segment(sim, Mode.LTE, split * MINUTE, 10 * MINUTE))
                    s.add(Segment(sim, Mode.NSA, MINUTE, split * MINUTE))
                    s.add(Segment(sim, Mode.SA, 0, MINUTE))
                    for (brief in listOf(true, false)) {
                        val card = screen.col()
                        screen.distribution(card, s, brief)
                        val texts = labels(card)
                        assertEquals(1, texts.count { it == "LTE·NSA" })
                        assertEquals(1, texts.count { it == "9분 0초" })
                        assertEquals(1, texts.count { it == "90.0%" })
                        assertTrue(texts.none { it in setOf("NSA 추정", "LTE 표시", "LTE 기반", "0%") })
                    }
                }
            }
        } finally {
            runner.runOnMainSync { screen.finish() }
        }
    }

    @Test fun bandOnlyUsersNeverOptInToCellOrCoordinateRecordingOnUpgrade() {
        val name = "record_test_${System.nanoTime()}"
        val isolated = object : ContextWrapper(ctx) {
            override fun getSharedPreferences(key: String, mode: Int) = ctx.getSharedPreferences(name, mode)
        }
        try {
            val opts = Options(isolated)
            assertEquals(Recording.OFF, opts.recording)
            ctx.getSharedPreferences(name, 0).edit().putBoolean("record_bands", true).commit()
            assertEquals(Recording.BANDS, opts.recording)
            opts.recording = Recording.PLACES
            assertEquals(Recording.PLACES, Options(isolated).recording)
            assertFalse(ctx.getSharedPreferences(name, 0).getBoolean("survey", false))
            opts.recording = Recording.SURVEY
            assertEquals(Recording.SURVEY, Options(isolated).recording)
            opts.recording = Recording.PLACES
            assertEquals(Recording.PLACES, Options(isolated).recording)
            opts.recording = Recording.CELLS
            assertEquals(Recording.CELLS, Options(isolated).recording)
            opts.recording = Recording.OFF
            assertFalse(opts.bands)
            opts.recording = Recording.BANDS
            assertEquals(Recording.BANDS, Options(isolated).recording)
        } finally { ctx.deleteSharedPreferences(name) }
    }

    @Test fun surveyMigrationPreservesOldPinsAndRestrictsQueriesToTheSameCellRadioChannelSimAndDate() {
        SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?).use { db ->
            ObservationStore.create(db)
            val p = Position(37.57, 126.98, 7, 0)
            val v = Observation(Line(1, "Test"), 101L, Signal(Mode.LTE, "B3", "sample", 1575), null, p)
            ObservationStore.insert(db, v)
            Journal.get(ctx).onUpgrade(db, 3, 4)
            assertEquals(v, ObservationStore.page(db, 1, 200, 1, 0, 101).points.single())
            val key = requireNotNull(SurveyKey.from(v.line, v.signal))
            val sample = SurveySample(p, 101, -102, 3)
            assertTrue(SurveyStore.read(db, key, 1, 200).isEmpty())
            for (other in listOf(key, key.copy(cell = "other"), key.copy(rat = Rat.NR),
                key.copy(sub = 3), key.copy(channel = 1576))) SurveyStore.insert(db, other, sample)
            SurveyStore.insert(db, key, sample.copy(wall = 201, ta = null))
            assertEquals(listOf(sample), SurveyStore.read(db, key, 1, 200))
            assertNull(SurveyStore.read(db, key, 201, 201).single().ta)
            repeat(650) { SurveyStore.insert(db, key, sample.copy(wall = 500L + it, dbm = null)) }
            val many = SurveyStore.read(db, key, 1, 2000)
            assertEquals(SurveyStore.MAX_READ, many.size)
            assertEquals(1149L, many.first().wall)
            assertNull(many.first().dbm)
        }
    }

    @Test fun earlierHistorySurvivesDatabaseUpgradeAndSelectiveLocationErasure() {
        SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?).use { db ->
            db.execSQL("CREATE TABLE spans (sub INTEGER, label TEXT, mode TEXT, start INTEGER, end INTEGER, band TEXT)")
            db.execSQL("INSERT INTO spans VALUES (1,'TEST','LTE',1,54000,'B3')")
            db.execSQL("CREATE TABLE events (sub INTEGER, label TEXT, at INTEGER, type TEXT, mode TEXT, duration INTEGER, note TEXT)")
            db.execSQL("INSERT INTO events VALUES (1,'TEST',11000,'BAND_CHANGE','LTE',0,'B8 → B3')")
            Journal.get(ctx).onUpgrade(db, 2, 3)
            val original = Observation(Line(1, "TEST"), 123L, Signal(Mode.SA, "n78", "ABC", 620000),
                Signal(Mode.NSA, "B3+n78", "DEF", 1500), Position(37.57, 126.98, 10, 4))
            ObservationStore.insert(db, original)
            ObservationStore.insert(db, original.copy(line = Line(2, "TEST 2")))
            ObservationStore.insert(db, original.copy(at = 124L, point = null, before = null))
            val result = mutableListOf<Observation>()
            ObservationStore.read(db, 122, 124, 1) { result.add(it) }
            assertEquals(2, result.size)
            assertEquals(original, result.last())
            assertNull(result.first().point)
            assertNull(result.first().before)
            result.clear()
            ObservationStore.read(db, 122, 124, 1, 0) { result.add(it) }
            assertEquals(listOf(original), result)
            repeat(200) { ObservationStore.insert(db, original.copy(at = 130L + it)) }
            result.clear()
            ObservationStore.read(db, 122, 500, 1, 200) { result.add(it) }
            assertEquals(listOf(original), result)
            val page = ObservationStore.page(db, 122, 500, 1, 0, original.at)
            assertEquals(200, page.offset)
            assertEquals(201, page.total)
            assertEquals(listOf(original), page.points)
            db.execSQL("INSERT INTO events VALUES (1,'TEST',123,'BAND_CHANGE','SA',0,'B3 → n78')")
            db.rawQuery(Journal.EVENTS_IN_RANGE, arrayOf("100", "12000")).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(0, c.getInt(8))
                assertTrue(c.moveToNext())
                assertEquals(1, c.getInt(8))
            }
            assertEquals(203, db.delete("observations", null, null))
            assertEquals("B3", db.compileStatement("SELECT band FROM spans").simpleQueryForString())
            assertEquals("B8 → B3", db.compileStatement("SELECT note FROM events WHERE at=11000").simpleQueryForString())
        }
    }

    @Test fun customLimitsSurviveRestartAndNeverResetReservationsWhenEdited() {
        val file = "limit_test_${System.nanoTime()}"
        val isolated = object : ContextWrapper(ctx) {
            override fun getSharedPreferences(name: String, mode: Int) = ctx.getSharedPreferences(file, mode)
        }
        try {
            val opts = Options(isolated)
            opts.setAuto(Line(7, "SIM 2"))
            opts.includeInitial = true
            opts.waitMinutes = 5
            assertEquals(Limit(0, 0), opts.limit())
            assertTrue(opts.reserve(7, true))
            opts.confirmed()
            val recorded = opts.limit()
            opts.setAutoLimit(AutoLimit.INTERVAL, 7)
            opts.setAutoLimit(AutoLimit.DAILY, 1)
            val restored = Options(isolated)
            assertEquals(recorded.copy(intervalMinutes = 7, dailyCap = 1), restored.limit())
            assertEquals(5, restored.waitMinutes)
            assertEquals(7, restored.autoId)
            assertTrue(restored.includeInitial)
            assertTrue(restored.onHold(7))
            assertFalse(restored.reserve(7, true, radioSlot = 1))
            assertFalse(restored.reserve(8, true))
            assertEquals(-1, restored.pendingRestore)
            assertEquals(recorded.lastTry, restored.limit().lastTry)
            assertTrue(restored.reserve(7, false))
            restored.confirmed()
            assertEquals(1, restored.limit().attemptsToday)
            restored.setAutoLimit(AutoLimit.DAILY, 6)
            assertEquals(5, restored.limit().remainingToday)
            assertTrue(restored.reserve(7, true, radioSlot = 1))
            restored.confirmed()
            val tomorrow = restored.limit(java.time.LocalDate.now().plusDays(1))
            assertEquals(0, tomorrow.attemptsToday)
            assertEquals(6, tomorrow.remainingToday)
            assertEquals(7, tomorrow.intervalMinutes)
            assertEquals(restored.limit().lastTry, tomorrow.lastTry)
            assertEquals(2, restored.limit().attemptsToday)
        } finally {
            ctx.deleteSharedPreferences(file)
        }
    }

    @Test fun radioApprovalAndPendingRecoveryAreBoundToTheTestedSimConfiguration() {
        val file = "options_test_${System.nanoTime()}"
        val isolated = object : ContextWrapper(ctx) {
            override fun getSharedPreferences(name: String, mode: Int) = ctx.getSharedPreferences(file, mode)
        }
        val line = Line(7, "SIM 2")
        val plan = requireNotNull(SimPlan.create(7, listOf(SimSlot(7, 1), SimSlot(8, 0))))
        val single = requireNotNull(SimPlan.create(7, listOf(SimSlot(7, 1))))
        try {
            val prefs = Options(isolated)
            assertEquals(ReconnectMode.DATA, prefs.method(7))
            prefs.setAuto(line)
            prefs.setMethod(7, ReconnectMode.STAGED)
            assertEquals(-1, prefs.autoId)
            assertEquals(ReconnectMode.DATA, prefs.method(8))
            assertFalse(prefs.radioAllowed(plan))
            prefs.markTest(plan)
            assertTrue(prefs.tested(plan))
            assertFalse(prefs.radioAllowed(plan))
            prefs.setAuto(line, plan)
            assertTrue(prefs.radioAllowed(plan))
            assertFalse(prefs.radioAllowed(single))
            assertFalse(prefs.radioAllowed(null))
            prefs.markTest(single)
            assertEquals(-1, prefs.autoId)
            prefs.markTest(plan)
            assertFalse(prefs.radioAllowed(plan))
            prefs.setAuto(line, plan)
            assertTrue(prefs.reserve(7, automatic = true))
            assertFalse(prefs.radioPending)
            prefs.confirmed()
            assertTrue(prefs.reserve(7, automatic = true, radioSlot = 1))
            val restarted = Options(isolated)
            assertTrue(restarted.radioPending)
            assertEquals(7, restarted.pendingRestore)
            assertEquals(1, restarted.pendingSlot)
            assertFalse(restarted.reserve(8, automatic = false))
            assertEquals(2, restarted.limit().attemptsToday)
            restarted.finishRepair()
            assertFalse(restarted.radioPending)
            assertFalse(restarted.tested(plan))
            assertEquals(-1, restarted.autoId)
            assertTrue(restarted.onHold(7))
        } finally {
            ctx.deleteSharedPreferences(file)
        }
    }

    @Test fun flightNeverInheritsAnotherMethodAndRejectsMissingConsent() {
        val file = "flight_test_${System.nanoTime()}"
        val isolated = object : ContextWrapper(ctx) {
            override fun getSharedPreferences(name: String, mode: Int) = ctx.getSharedPreferences(file, mode)
        }
        val line = Line(7, "SIM 2")
        val plan = requireNotNull(SimPlan.create(7, listOf(SimSlot(7, 1), SimSlot(8, 0))))
        val changed = SimPlan.create(7, listOf(SimSlot(7, 1)))
        try {
            val prefs = Options(isolated)
            prefs.setMethod(7, ReconnectMode.STAGED)
            prefs.markTest(plan)
            assertTrue(prefs.setAuto(line, plan))
            prefs.setMethod(7, ReconnectMode.FLIGHT)
            assertEquals(-1, prefs.autoId)
            assertFalse(prefs.setAuto(line, plan))
            assertFalse(prefs.tested(plan, true))
            assertTrue(prefs.tested(plan))
            prefs.markTest(plan, true)
            assertFalse(prefs.setAuto(line, changed))
            assertTrue(prefs.setAuto(line, plan))
            assertTrue(Options(isolated).approved(plan, ReconnectMode.FLIGHT))
            assertFalse(prefs.radioAllowed(plan))
            assertFalse(prefs.approved(changed, ReconnectMode.FLIGHT))
            assertTrue(prefs.reserve(7, automatic = true, flight = true))
            val restarted = Options(isolated)
            assertTrue(restarted.approved(plan, ReconnectMode.FLIGHT))
            restarted.suspendInterruptedTrial()
            assertEquals(-1, restarted.autoId)
            assertFalse(restarted.tested(plan, true))
            assertTrue(restarted.flightPending)
            assertFalse(restarted.radioPending)
            assertFalse(restarted.setAuto(line, plan))
            assertFalse(restarted.reserve(7, automatic = false))
            restarted.finishRepair()
            assertEquals(-1, restarted.autoId)
            assertFalse(restarted.flightPending)
            assertTrue(restarted.tested(plan))
            assertFalse(restarted.tested(plan, true))
            assertTrue(restarted.setAuto(line, dataOnly = true))
            assertEquals(ReconnectMode.DATA, restarted.method(7))
            assertEquals(7, restarted.autoId)
            assertFalse(restarted.approved(plan, ReconnectMode.FLIGHT))
            assertEquals(1, restarted.limit().attemptsToday)
        } finally { ctx.deleteSharedPreferences(file) }
    }

    @Test fun selectedAutomationUsesExplicitModeAndSlotsWithoutCreatingFakeTrials() {
        val file = "direct_${System.nanoTime()}"
        val isolated = object : ContextWrapper(ctx) {
            override fun getSharedPreferences(name: String, mode: Int) = ctx.getSharedPreferences(file, mode)
        }
        val line = Line(7, "SIM 2")
        val plan = requireNotNull(SimPlan.create(7, listOf(SimSlot(7, 1), SimSlot(8, 0))))
        val changed = requireNotNull(SimPlan.create(7, listOf(SimSlot(7, 1))))
        try {
            val prefs = Options(isolated)
            for (method in listOf(ReconnectMode.STAGED, ReconnectMode.FLIGHT)) {
                prefs.setMethod(7, method)
                assertEquals(-1, prefs.autoId)
                assertFalse(prefs.setAuto(line, confirmedMode = method))
                assertFalse(prefs.setAuto(line, plan, confirmedMode = ReconnectMode.RADIO))
                assertFalse(prefs.setAuto(line, plan))
                assertTrue(prefs.setAuto(line, plan, confirmedMode = method))
                val saved = Options(isolated)
                assertEquals(7, saved.autoId)
                assertEquals(method, saved.method(7))
                assertTrue(saved.approved(plan, method))
                assertEquals(method == ReconnectMode.STAGED, saved.radioAllowed(plan))
                assertFalse(saved.approved(plan, ReconnectMode.RADIO))
                assertFalse(saved.approved(changed, method))
                assertFalse(saved.tested(plan, method == ReconnectMode.FLIGHT))
                assertFalse(saved.includeInitial)
                assertEquals(0, saved.limit().attemptsToday)
                saved.markTest(plan, method == ReconnectMode.FLIGHT)
                assertTrue(saved.approved(plan, method))
                saved.markTest(null, method == ReconnectMode.FLIGHT)
                assertEquals(-1, saved.autoId)
            }
            prefs.setMethod(7, ReconnectMode.RADIO)
            assertFalse(prefs.setAuto(line, plan, confirmedMode = ReconnectMode.RADIO))
            prefs.setMethod(7, ReconnectMode.STAGED)
            assertTrue(prefs.setAuto(line, plan, confirmedMode = ReconnectMode.STAGED))
            prefs.setMethod(7, ReconnectMode.FLIGHT)
            assertEquals(-1, prefs.autoId)
            assertFalse(prefs.approved(plan, ReconnectMode.FLIGHT))
            assertTrue(prefs.setAuto(line, plan, confirmedMode = ReconnectMode.FLIGHT))
            assertTrue(prefs.reserve(7, true, flight = true))
            prefs.suspendInterruptedTrial()
            assertEquals(-1, prefs.autoId)
            assertFalse(prefs.setAuto(line, plan, confirmedMode = ReconnectMode.FLIGHT))
            prefs.finishRepair()
            assertTrue(prefs.setAuto(line, plan, confirmedMode = ReconnectMode.FLIGHT))
            isolated.getSharedPreferences(file, 0).edit().putString("auto_scope", "oldFirmware").apply()
            assertFalse(prefs.approved(plan, ReconnectMode.FLIGHT))
        } finally { ctx.deleteSharedPreferences(file) }
    }

    @Test fun previousBuildApprovalRequiresExistingTrialOnUpgrade() {
        val file = "legacy_auto_${System.nanoTime()}"
        val isolated = object : ContextWrapper(ctx) {
            override fun getSharedPreferences(name: String, mode: Int) = ctx.getSharedPreferences(file, mode)
        }
        try {
            val plan = requireNotNull(SimPlan.create(7, listOf(SimSlot(7, 1))))
            val store = isolated.getSharedPreferences(file, 0)
            store.edit().putString("method7", "FLIGHT").putString("auto_sims", plan.key)
                .putInt("auto", 7).putBoolean("auto_flight", true).apply()
            assertFalse(Options(isolated).approved(plan, ReconnectMode.FLIGHT))
            store.edit().putString("flight_trial", "${Build.VERSION.INCREMENTAL}/${plan.key}").apply()
            assertTrue(Options(isolated).approved(plan, ReconnectMode.FLIGHT))
            store.edit().putString("flight_trial", "old").apply()
            assertFalse(Options(isolated).approved(plan, ReconnectMode.FLIGHT))
        } finally { ctx.deleteSharedPreferences(file) }
    }

    @Suppress("DEPRECATION")
    @Test fun aboutVersionMatchesTheInstalledPackage() {
        val installed = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        assertEquals("v${installed.versionName}", installedVersion)
        assertEquals("5G SA 체크 $installedVersion · 빌드 ${installed.longVersionCode}", versionInfo)
    }

    @Test fun flightWarningCancelsAndNamesAllSims() {
        val note = Alerts(ctx).ongoing(Reading(mode = Mode.LTE), "비행기 모드 예정 · 눌러서 취소",
            SystemClock.elapsedRealtime() + COUNTDOWN, alert = true, sound = true, flightCycle = true)
        val body = note.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertTrue(body.contains("모든 SIM"))
        assertTrue(body.contains("비행기 모드"))
        assertTrue(note.contentIntent.isService)
        assertEquals(note.actions.first().actionIntent, note.contentIntent)
    }

    @Test fun secondStageNotificationNamesRiskAndCancelsDirectly() {
        val note = Alerts(ctx).ongoing(Reading(mode = Mode.NSA), "2단계 무선 재시작 예정 · 눌러서 취소",
            SystemClock.elapsedRealtime() + COUNTDOWN, alert = true, sound = true, radioRestart = true)
        val body = note.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertTrue(body.contains("2단계 무선 재시작"))
        assertTrue(body.contains("보조 SIM"))
        assertTrue(body.contains("전화"))
        assertTrue(note.contentIntent.isService)
        assertEquals(note.actions.first().actionIntent, note.contentIntent)
        assertTrue(note.actions.none { it.title.toString().contains("비행기") })
    }

    @Test fun threeModesHaveDistinctIconsAndTheRightNotificationCopy() {
        val alerts = Alerts(ctx)
        val expected = mapOf(Mode.SA to R.drawable.status_sa, Mode.NSA to R.drawable.status_nsa,
            Mode.LTE to R.drawable.status_lte)
        for ((mode, icon) in expected) {
            val note = alerts.ongoing(Reading(mode = mode), "실시간 감지 중")
            assertEquals(icon, note.smallIcon.resId)
            assertNotNull(ctx.getDrawable(icon))
            assertEquals("네트워크 모드: ${mode.mark}", note.extras.getString(Notification.EXTRA_TITLE))
            assertEquals("실시간 감지 중", note.extras.getString(Notification.EXTRA_TEXT))
            assertTrue(note.flags and Notification.FLAG_ONGOING_EVENT != 0)
            assertEquals(listOf("데이터 설정", "감지 중지"), note.actions.map { it.title.toString() })
        }
    }

    @Test fun countdownCanBeCancelledWithoutOpeningOrExpandingThePanel() {
        val alerts = Alerts(ctx)
        val r = Reading(mode = Mode.LTE)
        val normal = alerts.ongoing(r, "실시간 감지 중")
        val pending = alerts.ongoing(r, "재연결 예정 · 눌러서 취소",
            SystemClock.elapsedRealtime() + COUNTDOWN, alert = true, sound = true)
        assertEquals(Alerts.ALERT, pending.channelId)
        assertEquals(Mode.LTE.icon(), pending.smallIcon.resId)
        assertTrue(normal.contentIntent.isActivity)
        assertTrue(pending.contentIntent.isService)
        assertEquals("이번엔 건너뛰기", pending.actions.first().title.toString())
        assertEquals(pending.actions.first().actionIntent, pending.contentIntent)
        assertNotEquals(normal.contentIntent, pending.contentIntent)
    }

    @Test fun aMissCanOpenFlightSettingsButNeverIssuesAFlightCommand() {
        val alerts = Alerts(ctx)
        val note = alerts.ongoing(Reading(mode = Mode.LTE), "90초 후에도 LTE",
            alert = true, offerFlightSettings = true)
        assertEquals("비행기 모드 설정", note.actions.first().title.toString())
        assertTrue(note.actions.first().actionIntent.isActivity)
        assertTrue(note.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().contains("두 SIM"))
        val sa = alerts.ongoing(Reading(mode = Mode.SA), "실시간 감지 중", offerFlightSettings = true)
        assertFalse(sa.actions.any { it.title.toString().contains("비행기") })
    }

    @Test fun hardwareReportValuesMapToTheExpectedRadio() {
        assertEquals(Rat.NR, TelephonyManager.NETWORK_TYPE_NR.rat())
        assertEquals(Rat.LTE, TelephonyManager.NETWORK_TYPE_LTE.rat())
        assertEquals(Rat.UNKNOWN, TelephonyManager.NETWORK_TYPE_IWLAN.rat())
        assertEquals(Rat.UNKNOWN, TelephonyManager.NETWORK_TYPE_UNKNOWN.rat())
    }

    @Test fun androidTransportsApplyVpnOptInOnlyOnAnEligiblePath() {
        // Reproduce the transport combinations without creating or rerouting a real VPN.
        fun path(vararg types: Int): Route {
            val request = NetworkRequest.Builder().clearCapabilities().apply {
                types.forEach { addTransportType(it) }
            }.build()
            return androidRoute(request::hasTransport)
        }
        val vpn = NetworkCapabilities.TRANSPORT_VPN
        val cellular = NetworkCapabilities.TRANSPORT_CELLULAR
        val wifi = NetworkCapabilities.TRANSPORT_WIFI
        val mobile = Guard(1, 1, true, false, path(vpn, cellular), true, false, true)
        assertEquals(Route.MOBILE, path(cellular))
        assertEquals(Route.VPN_MOBILE, mobile.route)
        assertNotNull(mobile.blocked(1))
        assertNull(mobile.blocked(1, allowVpn = true))
        val hidden = mobile.copy(route = path(vpn))
        assertNotNull(hidden.blocked(1, true))
        assertNull(hidden.blocked(1, true, automatic = false))
        for (route in listOf(path(vpn, wifi), path(vpn, wifi, cellular),
                path(vpn, NetworkCapabilities.TRANSPORT_ETHERNET))) {
            assertFalse(route.canOptIn)
            assertNotNull(mobile.copy(route = route).blocked(1, true, automatic = false))
        }
    }

    @Test fun oldFlightCorrectionsOnlyMatchTheSameSimInsideTheObservationWindow() {
        SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?).use { db ->
            Journal.get(ctx).onCreate(db)
            fun add(sim: Int, at: Long, type: String, mode: String, duration: Long = 0, note: String = "") {
                db.execSQL("INSERT INTO events VALUES(?,?,?,?,?,?,?)",
                    arrayOf<Any>(sim, "SIM $sim", at, type, mode, duration, note))
            }
            add(1, 8_000, "MODE", "AIRPLANE")
            add(1, 11_000, "RECOVERED", "SA", 4000)
            add(2, 12_000, "RECOVERED", "SA", 5000)
            add(1, 13_000, "RECOVERED", "SA", 1000)
            add(1, 14_000, "RECOVERED", "SA", 7000, "자동")
            add(1, 15_000, "STILL_LOW", "LTE", 9000)
            db.rawQuery(Journal.EVENTS_IN_RANGE, arrayOf("10000", "16000")).use { c ->
                val flags = mutableListOf<Int>()
                while (c.moveToNext()) flags.add(c.getInt(7))
                assertEquals(listOf(1, 0, 0, 0, 1), flags)
            }
        }
    }

    @Test fun mapUsesNetworkButNoBackgroundLocationOrPhoneIdentifiers() {
        val perms = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().toSet()
        listOf(Manifest.permission.READ_PHONE_NUMBERS,
            Manifest.permission.READ_CALL_LOG, Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            Manifest.permission.MODIFY_PHONE_STATE
        ).forEach { assertFalse(it, it in perms) }
        assertTrue(Manifest.permission.ACCESS_FINE_LOCATION in perms)
        assertTrue(Manifest.permission.ACCESS_COARSE_LOCATION in perms)
        assertTrue(Manifest.permission.INTERNET in perms)
        assertFalse(android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted)
        assertFalse(ctx.packageManager.getActivityInfo(android.content.ComponentName(ctx, MapActivity::class.java), 0).exported)
    }

    @Test fun syntheticNsaNotificationPreview() {
        // Explicit emulator-only visual check. Never registers the test sample in the journal.
        if (InstrumentationRegistry.getArguments().getString("previewNsa") != "true") return
        if (Build.VERSION.SDK_INT >= 33) {
            assertEquals(PackageManager.PERMISSION_GRANTED, ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        }
        val nm = requireNotNull(ctx.getSystemService(NotificationManager::class.java))
        val mode = classify(true, false, true, Rat.LTE, Rat.LTE, Badge.FIVE_G)
        val sample = Reading(Line(1, "테스트 입력"), mode, Route.MOBILE, "LTE + 5G 표시 조합을 재현한 알림입니다.")
        val id = 5004
        try {
            nm.notify(id, Alerts(ctx).ongoing(sample, "실시간 감지 중 · 표시 테스트"))
            SystemClock.sleep(1000)
            assertEquals(Mode.NSA, mode)
            assertTrue(nm.activeNotifications.any { it.id == id && it.notification.smallIcon.resId == R.drawable.status_nsa })
            SystemClock.sleep(12_000)
        } finally {
            nm.cancel(id)
        }
    }
}
