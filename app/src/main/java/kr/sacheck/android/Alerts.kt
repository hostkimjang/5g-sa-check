package kr.sacheck.android

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.SystemClock
import android.provider.Settings

fun Context.internetSettings(): Intent {
    val actions = listOf(Settings.Panel.ACTION_INTERNET_CONNECTIVITY, Settings.ACTION_WIRELESS_SETTINGS, Settings.ACTION_SETTINGS)
    return actions.map { Intent(it).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        .firstOrNull { it.resolveActivity(packageManager) != null } ?: Intent(Settings.ACTION_SETTINGS)
}

fun Mode.icon(): Int = when (this) {
    Mode.SA -> R.drawable.status_sa
    Mode.NSA -> R.drawable.status_nsa
    Mode.LTE -> R.drawable.status_lte
    Mode.AIRPLANE, Mode.OFF -> R.drawable.status_pause
    Mode.OTHER -> R.drawable.status_other
    else -> R.drawable.status_unknown
}

@SuppressLint("MissingPermission")
class Alerts(private val ctx: Context) {
    private val nm = requireNotNull(ctx.getSystemService(NotificationManager::class.java))
    private val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    init {
        val channel = NotificationChannel(STATUS, "상단바 네트워크 모드", NotificationManager.IMPORTANCE_DEFAULT)
        channel.setSound(null, null)
        channel.enableVibration(false)
        channel.setShowBadge(false)
        val alert = NotificationChannel(ALERT, "SA 복귀 및 재연결 안내", NotificationManager.IMPORTANCE_DEFAULT)
        alert.setShowBadge(false)
        nm.createNotificationChannels(listOf(channel, alert))
    }

    fun visible() = nm.areNotificationsEnabled() && enabled(STATUS)
    fun canWarn() = visible() && enabled(ALERT)
    private fun enabled(channel: String) =
        (nm.getNotificationChannel(channel)?.importance ?: 0) >= NotificationManager.IMPORTANCE_LOW

    private fun open() = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), flags)
    private fun action(title: String, pending: PendingIntent) =
        Notification.Action.Builder(null, title, pending).build()
    private fun dataSettings() = action("데이터 설정",
        PendingIntent.getActivity(ctx, 1, ctx.internetSettings(), flags))
    private fun flightSettings() = action("비행기 모드 설정", PendingIntent.getActivity(ctx, 3,
        Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags))
    private fun send(cmd: String) = PendingIntent.getService(ctx, 2,
        Intent(ctx, MonitorService::class.java).setAction(cmd), flags)
    private fun command(title: String, cmd: String) = action(title, send(cmd))

    fun ongoing(
        r: Reading, status: String, deadline: Long? = null, alert: Boolean = false,
        sound: Boolean = false, offerFlightSettings: Boolean = false, radioRestart: Boolean = false,
        flightCycle: Boolean = false
    ): Notification {
        val countdown = deadline != null
        val title = "네트워크 모드: ${r.mode.mark}"
        val explainFlight = offerFlightSettings && !countdown && r.mode.fallback
        val explanation = when {
            countdown && flightCycle -> "휴대폰 전체의 비행기 모드를 켰다 꺼요. 모든 SIM의 전화·문자·데이터가 끊깁니다."
            countdown && radioRestart -> "이 SIM의 전화·문자·데이터가 끊기며 보조 SIM에도 영향이 있을 수 있어요."
            countdown -> "모바일 데이터를 껐다 켜는 동안 연결이 잠시 끊깁니다."
            explainFlight -> "비행기 모드를 직접 켰다 끄면 다시 망을 찾습니다. 두 SIM의 통화와 데이터가 모두 끊길 수 있어요."
            else -> r.reason
        }
        val line = listOfNotNull(r.line.label, r.route.label, r.band.label).joinToString(" · ")
        val detail = listOf(status, line, explanation).joinToString("\n")
        val builder = Notification.Builder(ctx, if (alert) ALERT else STATUS)
            .setSmallIcon(r.mode.icon())
            .setColor(Color.rgb(0, 121, 109))
            .setContentTitle(title).setContentText(status)
            .setStyle(Notification.BigTextStyle().bigText(detail))
            .setContentIntent(if (countdown) send(MonitorService.SKIP) else open())
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true).setOnlyAlertOnce(!sound).setShowWhen(countdown)
        if (deadline != null) {
            builder.setWhen(System.currentTimeMillis() + (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                .setUsesChronometer(true).setChronometerCountDown(true)
                .addAction(command("이번엔 건너뛰기", MonitorService.SKIP))
        }
        if (explainFlight) builder.addAction(flightSettings())
        return builder.addAction(dataSettings()).addAction(command("감지 중지", MonitorService.STOP)).build()
    }

    // A second notification can make Android replace the SA/NSA glyph with an app group icon.
    // Keep the same foreground ID for all phases, including the cancellable countdown.
    fun show(notification: Notification) = nm.notify(ONGOING_ID, notification)

    fun restoreWarning(text: String, radio: Boolean = false, flight: Boolean = false) {
        if (!visible()) return
        show(Notification.Builder(ctx, if (canWarn()) ALERT else STATUS)
            .setSmallIcon(Mode.OFF.icon()).setContentTitle(when {
                flight -> "비행기 모드 해제·수신 확인 필요"
                radio -> "회선 복구 확인 필요"
                else -> "모바일 데이터 확인 필요"
            })
            .setContentText(text).setContentIntent(open()).setAutoCancel(true)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .addAction(when {
                flight -> flightSettings()
                radio -> action("회선 복구", open())
                else -> dataSettings()
            }).build())
    }

    fun warningPresent(): Boolean = nm.activeNotifications.any {
        it.id == ONGOING_ID && it.notification.contentIntent?.isService == true
    }
    fun needsRefresh(): Boolean = nm.activeNotifications.none { it.id == ONGOING_ID }

    companion object {
        const val STATUS = "radio_status"
        const val ALERT = "radio_recovery"
        const val ONGOING_ID = 41
    }
}
