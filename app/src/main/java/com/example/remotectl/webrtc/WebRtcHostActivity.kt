package com.example.remotectl.webrtc

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.example.remotectl.AppLog
import com.example.remotectl.Prefs
import com.example.remotectl.databinding.ActivityWebrtcHostBinding
import com.example.remotectl.host.ControlAccessibilityService
import kotlin.random.Random

/** B(피조종) 인터넷 모드 화면. */
class WebRtcHostActivity : AppCompatActivity() {

    private lateinit var b: ActivityWebrtcHostBinding
    private lateinit var mpm: MediaProjectionManager
    private var sharing = false
    private val prefs by lazy { Prefs(this) }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val svc = Intent(this, WebRtcHostService::class.java).apply {
                putExtra(WebRtcHostService.EXTRA_CODE, result.resultCode)
                putExtra(WebRtcHostService.EXTRA_DATA, result.data)
                putExtra(WebRtcHostService.EXTRA_ROOM, b.editCode.text.toString().trim())
                putExtra(WebRtcHostService.EXTRA_URL, b.editUrl.text.toString().trim())
                putExtra(WebRtcHostService.EXTRA_TURN_URL, b.editTurnUrl.text.toString().trim())
                putExtra(WebRtcHostService.EXTRA_TURN_USER, b.editTurnUser.text.toString().trim())
                putExtra(WebRtcHostService.EXTRA_TURN_CRED, b.editTurnCred.text.toString().trim())
                putExtra(WebRtcHostService.EXTRA_CF_KEY, b.editCfKey.text.toString().trim())
                putExtra(WebRtcHostService.EXTRA_CF_TOKEN, b.editCfToken.text.toString().trim())
                putExtra(WebRtcHostService.EXTRA_FORCE_RELAY,
                    if (prefs.has(Prefs.FORCE_RELAY)) prefs.get(Prefs.FORCE_RELAY) == "1"
                    else b.editCfKey.text.toString().isNotBlank())
                putExtra(WebRtcHostService.EXTRA_PIN, b.editPin.text.toString().trim())
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc)
            else startService(svc)
            sharing = true
            sharingSince = android.os.SystemClock.elapsedRealtime()
            AppLog.log("호스트화면", "화면 공유 권한 승인 → 서비스 시작")
            b.btnStart.text = "공유 중지"
            b.txtStatus.text = "공유 중입니다. A 폰에서 같은 코드로 접속하세요."
        } else {
            AppLog.log("호스트화면", "화면 공유 권한 거부됨")
            b.txtStatus.text = "화면 공유 권한이 거부되었습니다."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(this)
        AppLog.log("호스트화면", "열림")
        b = ActivityWebrtcHostBinding.inflate(layoutInflater)
        setContentView(b.root)
        mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        // 지난 값 재사용 (A의 저장된 코드/PIN이 계속 맞도록). 처음이면 랜덤 생성.
        b.editUrl.setText(prefs.get(Prefs.NET_URL, RtcConfig.DEFAULT_SIGNALING_URL))
        b.editCode.setText(prefs.get(Prefs.NET_CODE, Random.nextInt(100000, 999999).toString()))
        b.editPin.setText(prefs.get(Prefs.NET_PIN, Random.nextInt(1000, 9999).toString()))
        b.editTurnUrl.setText(prefs.get(Prefs.NET_TURN_URL))
        b.editTurnUser.setText(prefs.get(Prefs.NET_TURN_USER))
        b.editTurnCred.setText(prefs.get(Prefs.NET_TURN_CRED))
        b.editCfKey.setText(prefs.get(Prefs.CF_KEY_ID))
        b.editCfToken.setText(prefs.get(Prefs.CF_TOKEN))

        b.btnCopyLog.setOnClickListener {
            val ok = AppLog.copyToClipboard(this)
            android.widget.Toast.makeText(this,
                if (ok) "로그를 복사했습니다. 대화창에 붙여넣으세요" else "복사 실패", android.widget.Toast.LENGTH_LONG).show()
        }
        b.btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        b.btnStart.setOnClickListener {
            if (!sharing) {
                if (!isAccessibilityEnabled()) {
                    b.txtStatus.text = "먼저 접근성 서비스를 켜주세요."
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    return@setOnClickListener
                }
                if (b.editCode.text.toString().isBlank() || b.editUrl.text.toString().isBlank()
                    || b.editPin.text.toString().isBlank()) {
                    b.txtStatus.text = "방 코드·신호 서버 주소·PIN을 입력하세요."
                    return@setOnClickListener
                }
                // 다음에도 같은 코드/PIN 쓰도록 저장
                prefs.put(Prefs.NET_URL, b.editUrl.text.toString().trim())
                prefs.put(Prefs.NET_CODE, b.editCode.text.toString().trim())
                prefs.put(Prefs.NET_PIN, b.editPin.text.toString().trim())
                prefs.put(Prefs.NET_TURN_URL, b.editTurnUrl.text.toString().trim())
                prefs.put(Prefs.NET_TURN_USER, b.editTurnUser.text.toString().trim())
                prefs.put(Prefs.NET_TURN_CRED, b.editTurnCred.text.toString().trim())
                prefs.put(Prefs.CF_KEY_ID, b.editCfKey.text.toString().trim())
                prefs.put(Prefs.CF_TOKEN, b.editCfToken.text.toString().trim())
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
            } else {
                AppLog.log("호스트화면", "'공유 중지' 버튼")
                // stopService() 는 action 을 전달하지 않고 메인 스레드에서 무겁게 해제해 앱이 멈췄다 → 중지 명령으로 보낸다.
                try {
                    startService(Intent(this, WebRtcHostService::class.java).apply {
                        action = WebRtcHostService.ACTION_STOP
                    })
                } catch (e: Exception) {
                    AppLog.log("호스트화면", "중지 명령 실패: ${e.message} → stopService")
                    try { stopService(Intent(this, WebRtcHostService::class.java)) } catch (_: Exception) {}
                }
                sharing = false
                b.btnStart.text = "화면 공유 시작"
                b.txtStatus.text = "중지되었습니다."
            }
        }
    }

    private var sharingSince = 0L
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    // 서비스의 실제 상태를 1초마다 화면에 맞춘다(화면을 나갔다 와도 '공유 중/중지' 표시가 어긋나지 않게)
    private val syncUi = object : Runnable {
        override fun run() {
            val running = WebRtcHostService.running
            val recentlyStarted = android.os.SystemClock.elapsedRealtime() - sharingSince < 6000
            if (running) {
                sharing = true
                b.btnStart.text = "공유 중지"
                b.txtStatus.text = "공유 중입니다. " + WebRtcHostService.state
            } else if (sharing && !recentlyStarted) {
                sharing = false
                b.btnStart.text = "화면 공유 시작"
                b.txtStatus.text = "중지되었습니다."
            } else if (!sharing && b.btnStart.text != "화면 공유 시작") {
                b.btnStart.text = "화면 공유 시작"
            }
            uiHandler.postDelayed(this, 1000)
        }
    }

    private var askedBattery = false

    /** 충전 중이 아닐 때 절전(Doze)이 앱의 네트워크를 막아 연결이 안 되는 문제 → 배터리 최적화 예외로 두도록 안내. */
    private fun ensureBatteryExemption() {
        if (Build.VERSION.SDK_INT < 23 || askedBattery) return
        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        askedBattery = true
        android.app.AlertDialog.Builder(this)
            .setTitle("항상 접속되게 하려면")
            .setMessage("충전 중이 아니고 화면이 꺼져 있으면 폰이 절전 모드로 들어가 접속이 안 될 수 있습니다.\n\n" +
                "다음 화면에서 '허용'을 눌러 이 앱을 배터리 최적화에서 제외해 주세요.\n" +
                "(삼성: 설정 → 배터리 → 백그라운드 사용 제한 → 이 앱을 '제한 없음'으로 두면 더 확실합니다)")
            .setPositiveButton("설정 열기") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        android.net.Uri.parse("package:$packageName")))
                } catch (_: Exception) {
                    try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) {}
                }
            }
            .setNegativeButton("나중에", null)
            .show()
    }

    override fun onPause() {
        uiHandler.removeCallbacks(syncUi)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        uiHandler.removeCallbacks(syncUi); uiHandler.post(syncUi)
        ensureBatteryExemption()
        b.txtAccessibility.text = if (isAccessibilityEnabled())
            "접근성 서비스: 켜짐 ✓" else "접근성 서비스: 꺼짐 (조종하려면 필요)"
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expected = "$packageName/${ControlAccessibilityService::class.java.name}"
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabled)
        while (splitter.hasNext()) if (splitter.next().equals(expected, true)) return true
        return false
    }
}
