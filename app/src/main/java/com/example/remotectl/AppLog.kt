package com.example.remotectl

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 연결/끊김 진단 로그. 메모리 + 파일에 쌓아 두었다가 [dump] 로 한 번에 복사해 분석에 쓴다.
 * 비밀번호(PIN)·방 코드·인증값은 절대 기록하지 않는다.
 */
object AppLog {
    private const val FILE = "rc_log.txt"
    private const val KEEP_LINES = 700
    private const val MAX_BYTES = 300_000L

    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    @Volatile private var appCtx: Context? = null
    private var file: File? = null

    @Synchronized
    fun init(ctx: Context) {
        if (appCtx != null) return
        appCtx = ctx.applicationContext
        file = File(appCtx!!.filesDir, FILE)
        try {
            file?.takeIf { it.exists() }?.readLines()?.takeLast(KEEP_LINES)?.forEach { lines.addLast(it) }
        } catch (_: Exception) {}
        log("앱", "프로세스 시작 v${BuildConfig.VERSION_NAME}")
    }

    @Synchronized
    fun log(tag: String, msg: String) {
        val line = "${fmt.format(Date())} [$tag] $msg"
        lines.addLast(line)
        while (lines.size > KEEP_LINES) lines.removeFirst()
        android.util.Log.i("RC-$tag", msg)
        try {
            val f = file ?: return
            if (f.length() > MAX_BYTES) f.writeText(lines.joinToString("\n") + "\n")
            else f.appendText(line + "\n")
        } catch (_: Exception) {}
    }

    @Synchronized
    fun clear() {
        lines.clear()
        try { file?.delete() } catch (_: Exception) {}
    }

    /** 복사해서 붙여넣을 전체 텍스트(기기·배터리·네트워크 상태 머리말 + 로그). */
    @Synchronized
    fun dump(): String {
        val sb = StringBuilder()
        sb.append("=== 원격조종 로그 v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) ===\n")
        sb.append("기기: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
        sb.append("시각: ${fmt.format(Date())}\n")
        try {
            val c = appCtx
            if (c != null) {
                val pm = c.getSystemService(Context.POWER_SERVICE) as PowerManager
                val bat = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val lvl = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val st = bat?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                val charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
                val ignoring = if (Build.VERSION.SDK_INT >= 23) pm.isIgnoringBatteryOptimizations(c.packageName) else true
                sb.append("배터리: ${lvl}% ${if (charging) "충전중" else "충전 안 함"} / 배터리 최적화 제외: ${if (ignoring) "예" else "아니오"} / 화면: ${if (pm.isInteractive) "켜짐" else "꺼짐"}\n")
                val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                val nc = cm.getNetworkCapabilities(cm.activeNetwork)
                val net = when {
                    nc == null -> "없음"
                    nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "와이파이"
                    nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "모바일"
                    else -> "기타"
                }
                sb.append("네트워크: $net\n")
            }
        } catch (_: Exception) {}
        sb.append("-----\n")
        lines.forEach { sb.append(it).append('\n') }
        return sb.toString()
    }

    /** 클립보드에 복사. 성공 여부 반환. */
    fun copyToClipboard(ctx: Context): Boolean = try {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("원격조종 로그", dump()))
        true
    } catch (_: Exception) { false }
}
