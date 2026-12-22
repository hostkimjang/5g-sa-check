package kr.sacheck.android

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import android.telephony.TelephonyManager
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class StatusTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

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

    @Test fun optionalCellAccessNeverRequestsBackgroundLocationIdentifiersOrNetworkAccess() {
        val perms = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().toSet()
        listOf(Manifest.permission.INTERNET, Manifest.permission.READ_PHONE_NUMBERS,
            Manifest.permission.READ_CALL_LOG, Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            Manifest.permission.MODIFY_PHONE_STATE
        ).forEach { assertFalse(it, it in perms) }
        assertTrue(Manifest.permission.ACCESS_FINE_LOCATION in perms)
        assertTrue(Manifest.permission.ACCESS_COARSE_LOCATION in perms)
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
