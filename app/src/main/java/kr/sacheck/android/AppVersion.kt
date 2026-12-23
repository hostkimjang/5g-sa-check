package kr.sacheck.android

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.widget.LinearLayout

internal const val RELEASES = "https://github.com/hostkimjang/5g-sa-check/releases"
internal val installedVersion get() = "v${BuildConfig.VERSION_NAME}"
internal val versionInfo get() = "5G SA 체크 $installedVersion · 빌드 ${BuildConfig.VERSION_CODE}"

internal fun MainActivity.settingsTitle(header: LinearLayout) {
    val title = header.put(row(), left = 9, weight = 1f)
    title.put(text("설정", 25, ink, 750))
    val badge = title.put(row(), left = 7)
    badge.minimumHeight = 48.dp
    badge.put(text(installedVersion, 13, accent, 700).apply {
        gravity = Gravity.CENTER
        background = shape(soft, 20)
        pad(11, 5)
    })
    badge.contentDescription = "앱 버전 $installedVersion, 빌드 ${BuildConfig.VERSION_CODE}. 앱 정보 열기"
    badge.tap { showAppInfo() }
}

private fun MainActivity.showAppInfo() {
    val body = col().apply { pad(22, 14) }
    val brand = body.put(row(), top = 6).apply { pad(15); background = shape(soft, 19) }
    brand.icon(Glyph.SIGNAL, accent, 34)
    val labels = brand.put(col(), left = 12, weight = 1f)
    labels.label("5G SA 체크", 19, ink, 750)
    labels.label("$installedVersion  ·  빌드 ${BuildConfig.VERSION_CODE}", 14, accent, 650, 5)
    body.label("현재 설치된 앱 버전이에요. 문제를 알릴 때 버전과 빌드 번호를 함께 복사할 수 있어요.", 14, muted, top = 16)
    body.setting("버전 정보 복사") {
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("앱 버전", versionInfo))
        if (android.os.Build.VERSION.SDK_INT < 33) toast("버전 정보를 복사했어요.")
    }
    body.divider(0)
    body.setting("이 버전의 변경 내역", "GitHub에서 열기") {
        open(Intent(Intent.ACTION_VIEW, Uri.parse("$RELEASES/tag/$installedVersion")))
    }
    AlertDialog.Builder(this).setView(android.widget.ScrollView(this).apply { addView(body) })
        .setPositiveButton("닫기", null).show()
}
