package com.example.remotectl

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.appcompat.app.AlertDialog
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * 조용한 크래시(에러창 없이 튕김)를 잡기 위한 간단한 기록기.
 * - install(): 처리 안 된 예외를 파일에 저장한 뒤 기존 동작(종료)을 이어감.
 * - showIfAny(): 다음 실행 때 저장된 오류가 있으면 화면에 띄우고 지움.
 */
object CrashReporter {
    private const val FILE = "last_crash.txt"

    fun install(ctx: Context) {
        val app = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = StringWriter()
                e.printStackTrace(PrintWriter(sw))
                val text = "v${BuildConfig.VERSION_NAME}  (thread: ${t.name})\n\n$sw"
                app.openFileOutput(FILE, Context.MODE_PRIVATE).use { it.write(text.toByteArray()) }
                AppLog.log("크래시", "${e.javaClass.simpleName}: ${e.message} (thread ${t.name})\n${sw.toString().lines().take(12).joinToString("\n")}")
            } catch (_: Exception) {}
            prev?.uncaughtException(t, e)
        }
    }

    fun showIfAny(activity: Activity) {
        val f = File(activity.filesDir, FILE)
        if (!f.exists()) return
        val text = try { f.readText() } catch (_: Exception) { "" }
        try { f.delete() } catch (_: Exception) {}
        if (text.isBlank()) return
        AlertDialog.Builder(activity)
            .setTitle("마지막 오류 (개발용)")
            .setMessage(text.take(4000))
            .setPositiveButton("복사") { _, _ ->
                try {
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("crash", text))
                } catch (_: Exception) {}
            }
            .setNegativeButton("닫기", null)
            .show()
    }
}
