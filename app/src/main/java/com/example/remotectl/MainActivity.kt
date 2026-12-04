package com.example.remotectl

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.example.remotectl.client.ClientActivity
import com.example.remotectl.databinding.ActivityMainBinding
import com.example.remotectl.host.HostActivity
import com.example.remotectl.update.UpdateManager
import com.example.remotectl.webrtc.WebRtcClientActivity
import com.example.remotectl.webrtc.WebRtcHostActivity

/** 실행 시 연결 모드(와이파이 / 인터넷)와 역할(조종 / 피조종)을 고른다. */
class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private val prefs by lazy { Prefs(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        CrashReporter.install(this)
        CrashReporter.showIfAny(this)   // 지난번에 조용히 튕겼으면 그 오류를 보여줌

        b.txtVersion.text = "v${BuildConfig.VERSION_NAME}"

        b.btnController.setOnClickListener {
            val internet = b.radioInternet.isChecked
            startActivity(Intent(this,
                if (internet) WebRtcClientActivity::class.java else ClientActivity::class.java))
        }
        b.btnControlled.setOnClickListener {
            val internet = b.radioInternet.isChecked
            startActivity(Intent(this,
                if (internet) WebRtcHostActivity::class.java else HostActivity::class.java))
        }

        b.btnQuickConnect.setOnClickListener { quickConnect() }
        b.btnUpdate.setOnClickListener { checkUpdate(manual = true) }

        // 위젯에서 진입하면 바로 연결
        if (intent?.getBooleanExtra(EXTRA_QUICK, false) == true) {
            intent.removeExtra(EXTRA_QUICK) // 한 번만
            quickConnect()
        }

        showUpdatedNoticeIfAny()
        checkUpdate(manual = false)
    }

    /** 직전 실행보다 버전이 올라갔으면 "업데이트됐다"고 알려준다. */
    private fun showUpdatedNoticeIfAny() {
        val last = prefs.get(Prefs.LAST_VERSION_CODE, "0").toIntOrNull() ?: 0
        val now = BuildConfig.VERSION_CODE
        prefs.put(Prefs.LAST_VERSION_CODE, now.toString())
        if (last == 0 || last >= now) return   // 첫 설치이거나 변동 없음
        val notes = if (prefs.get(Prefs.PENDING_UPDATE_CODE) == now.toString())
            prefs.get(Prefs.PENDING_UPDATE_NOTES) else ""
        prefs.put(Prefs.PENDING_UPDATE_CODE, "")
        prefs.put(Prefs.PENDING_UPDATE_NOTES, "")
        AlertDialog.Builder(this)
            .setTitle("업데이트 완료")
            .setMessage("v${BuildConfig.VERSION_NAME} 버전으로 업데이트되었습니다." +
                if (notes.isBlank()) "" else "\n\n$notes")
            .setPositiveButton("확인", null)
            .show()
    }

    // 앱이 이미 실행 중일 때 위젯을 누르면 여기로 들어온다
    override fun onNewIntent(newIntent: Intent) {
        super.onNewIntent(newIntent)
        setIntent(newIntent)
        if (newIntent.getBooleanExtra(EXTRA_QUICK, false) == true) {
            newIntent.removeExtra(EXTRA_QUICK)
            quickConnect()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshQuickButton()
    }

    private fun refreshQuickButton() {
        val info = lastConnectionLabel()
        if (info == null) {
            b.btnQuickConnect.visibility = View.GONE
        } else {
            b.btnQuickConnect.visibility = View.VISIBLE
            b.btnQuickConnect.text = "⚡ 최근 연결로 바로 연결\n$info"
        }
    }

    /** 최근 연결이 있으면 "모드 · 코드/IP" 라벨, 없으면 null */
    private fun lastConnectionLabel(): String? {
        return when (prefs.get(Prefs.LAST_MODE)) {
            "internet" ->
                if (prefs.has(Prefs.NET_CODE) && prefs.has(Prefs.NET_PIN))
                    "인터넷 · 코드 ${prefs.get(Prefs.NET_CODE)}" else null
            "wifi" ->
                if (prefs.has(Prefs.WIFI_IP) && prefs.has(Prefs.WIFI_PIN))
                    "와이파이 · ${prefs.get(Prefs.WIFI_IP)}" else null
            else -> null
        }
    }

    private fun quickConnect() {
        val mode = prefs.get(Prefs.LAST_MODE)
        val target = when (mode) {
            "internet" -> WebRtcClientActivity::class.java
            "wifi" -> ClientActivity::class.java
            else -> { return }
        }
        val extraKey = if (mode == "internet")
            WebRtcClientActivity.EXTRA_AUTOCONNECT else ClientActivity.EXTRA_AUTOCONNECT
        startActivity(Intent(this, target).putExtra(extraKey, true))
    }

    private fun checkUpdate(manual: Boolean) {
        if (manual) b.txtVersion.text = "업데이트 확인 중…"
        UpdateManager.check(
            onResult = { info ->
                runOnUiThread {
                    b.txtVersion.text = "v${BuildConfig.VERSION_NAME}"
                    if (info == null) { if (manual) toast("최신 버전입니다") }
                    else if (manual || !canAutoInstall()) showUpdateDialog(info)
                    else autoUpdate(info)
                }
            },
            onError = { msg ->
                runOnUiThread {
                    b.txtVersion.text = "v${BuildConfig.VERSION_NAME}"
                    if (manual) toast("확인 실패: $msg")
                }
            }
        )
    }

    /** '알 수 없는 앱 설치' 권한이 있어야 자동으로 받아 설치할 수 있다. */
    private fun canAutoInstall(): Boolean =
        android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O ||
            packageManager.canRequestPackageInstalls()

    /** 확인창 없이 바로 내려받아 설치 화면까지 띄운다. */
    private fun autoUpdate(info: UpdateManager.Info) {
        toast("새 버전 v${info.versionName} 자동 업데이트 중…")
        startDownload(info)
    }

    private fun startDownload(info: UpdateManager.Info) {
        // 설치 후 첫 실행에서 보여줄 변경 내용을 미리 저장
        prefs.put(Prefs.PENDING_UPDATE_CODE, info.versionCode.toString())
        prefs.put(Prefs.PENDING_UPDATE_NOTES, info.notes)
        UpdateManager.downloadAndInstall(this, info) { s -> runOnUiThread { toast(s) } }
    }

    private fun showUpdateDialog(info: UpdateManager.Info) {
        AlertDialog.Builder(this)
            .setTitle("새 버전 ${info.versionName}")
            .setMessage(if (info.notes.isBlank()) "업데이트가 있습니다." else info.notes)
            .setPositiveButton("업데이트") { _, _ -> startDownload(info) }
            .setNegativeButton("나중에", null)
            .show()
    }

    private fun toast(m: String) =
        android.widget.Toast.makeText(this, m, android.widget.Toast.LENGTH_SHORT).show()

    companion object {
        const val EXTRA_QUICK = "quick"
    }
}
