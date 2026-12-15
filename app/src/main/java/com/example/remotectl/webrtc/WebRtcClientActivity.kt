package com.example.remotectl.webrtc

import android.annotation.SuppressLint
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import com.example.remotectl.AppLog
import com.example.remotectl.Prefs
import com.example.remotectl.databinding.ActivityWebrtcClientBinding
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RendererCommon
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import kotlin.math.abs

/** A(조종) 인터넷 모드. 상대 화면을 받아 보여주고 터치로 조종. */
class WebRtcClientActivity : AppCompatActivity() {

    private lateinit var b: ActivityWebrtcClientBinding
    private lateinit var eglBase: EglBase
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var signaling: SignalingClient? = null
    private var dataChannel: DataChannel? = null
    @Volatile private var remoteTrack: VideoTrack? = null
    // 현재 보고 있는 영역(전체 화면 기준 0~1). 전체=(0,0,1,1)
    private val curCrop = floatArrayOf(0f, 0f, 1f, 1f)
    @Volatile private var offerSent = false
    @Volatile private var gotOffer = false
    @Volatile private var authTries = 0
    private var pin = ""
    private val prefs by lazy { Prefs(this) }
    private var reconnectOnResume = false
    private var qualityIndex = RtcConfig.DEFAULT_QUALITY_INDEX
    private var lastRecovery = 0L
    @Volatile private var connecting = false
    private var cachedIce: List<PeerConnection.IceServer>? = null
    private var debugOn = false
    @Volatile private var cfStatus = "미설정"
    @Volatile private var relayAvailable = false
    private var dbgLastBytes = 0L
    private var dbgLastTime = 0L
    private val debugRunnable = object : Runnable {
        override fun run() { updateDebug(); mainHandler.postDelayed(this, 1500) }
    }
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val recoveryRunnable = Runnable { recoverConnection() }

    // 중계 사용량 측정 (5초마다 통계 확인)
    private var lastTransportBytes = 0L
    private val statsRunnable = object : Runnable {
        override fun run() {
            pollUsage()
            mainHandler.postDelayed(this, 5000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityWebrtcClientBinding.inflate(layoutInflater)
        setContentView(b.root)
        AppLog.init(this)
        AppLog.log("조종", "화면 열림")

        // 시스템 바(상태바/네비게이션바)만큼 여백 → 영상은 상태바 아래, 버튼은 네비바 위
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(b.contentRoot) { v, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            // 재연결 버튼이 상태바에 가리지 않게 상단/우측 여백을 인셋만큼 내림
            val d = resources.displayMetrics.density
            (b.topButtons.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { lp ->
                lp.topMargin = bars.top + (6 * d).toInt()
                lp.marginEnd = bars.right + (10 * d).toInt()
                b.topButtons.layoutParams = lp
            }
            insets
        }

        // 지난 연결값 자동 채움 (즐겨찾기)
        b.editUrl.setText(prefs.get(Prefs.NET_URL, RtcConfig.DEFAULT_SIGNALING_URL))
        b.editCode.setText(prefs.get(Prefs.NET_CODE))
        b.editPin.setText(prefs.get(Prefs.NET_PIN))
        b.editTurnUrl.setText(prefs.get(Prefs.NET_TURN_URL))
        b.editTurnUser.setText(prefs.get(Prefs.NET_TURN_USER))
        b.editTurnCred.setText(prefs.get(Prefs.NET_TURN_CRED))
        b.editCfKey.setText(prefs.get(Prefs.CF_KEY_ID))
        b.editCfToken.setText(prefs.get(Prefs.CF_TOKEN))
        // 기본은 '자동'(체크 해제): 같은 와이파이면 직접, LTE면 중계. 체크하면 항상 중계.
        b.chkForceRelay.isChecked = prefs.get(Prefs.FORCE_RELAY) == "1"
        b.txtUsage.text = UsageMeter.label(prefs)

        val hasSaved = prefs.has(Prefs.NET_URL) && prefs.has(Prefs.NET_CODE) && prefs.has(Prefs.NET_PIN)
        b.btnQuick.visibility = if (hasSaved) View.VISIBLE else View.GONE
        b.btnQuick.text = "지난 연결로 바로 접속 (코드 ${prefs.get(Prefs.NET_CODE)})"
        b.btnQuick.setOnClickListener { b.btnConnect.performClick() }

        eglBase = EglBase.create()
        b.renderer.init(eglBase.eglBaseContext, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                setStatus("영상 수신 중")
                // 데이터채널이 열렸으니 현재 화질·영역 설정을 B에 반영
                mainHandler.postDelayed({ sendQuality(); sendCropSync() }, 500)
            }
            override fun onFrameResolutionChanged(w: Int, h: Int, rotation: Int) {
                runOnUiThread {
                    fitRenderer(if (rotation % 180 == 0) w else h,
                                if (rotation % 180 == 0) h else w)
                    // 새 영역 영상이 도착함 → 레이아웃이 바뀐 '다음'에 확대 해제(순서가 어긋나면 화면이 튄다).
                    // 요청 직후(0.25초 안)에 오는 이전 영상의 콜백은 무시.
                    if (pendingZoomReset && System.currentTimeMillis() - cropSentAt > 250) {
                        pendingZoomReset = false
                        b.rendererContainer.post { resetZoom() }
                    }
                }
            }
        })
        b.renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        b.renderer.setEnableHardwareScaler(true)

        // PeerConnectionFactory 는 한 번만 생성 (재접속 때 재사용)
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(applicationContext)
                .createInitializationOptions()
        )
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .createPeerConnectionFactory()

        b.btnConnect.setOnClickListener {
            val url = b.editUrl.text.toString().trim()
            val code = b.editCode.text.toString().trim()
            pin = b.editPin.text.toString().trim()
            if (url.isBlank() || code.isBlank()) { toast("서버 주소와 코드를 입력하세요"); return@setOnClickListener }
            if (pin.isBlank()) { toast("연결 PIN을 입력하세요"); return@setOnClickListener }
            // 다음에 바로 쓰도록 저장
            prefs.put(Prefs.LAST_MODE, "internet")
            prefs.put(Prefs.NET_URL, url)
            prefs.put(Prefs.NET_CODE, code)
            prefs.put(Prefs.NET_PIN, pin)
            prefs.put(Prefs.NET_TURN_URL, b.editTurnUrl.text.toString().trim())
            prefs.put(Prefs.NET_TURN_USER, b.editTurnUser.text.toString().trim())
            prefs.put(Prefs.NET_TURN_CRED, b.editTurnCred.text.toString().trim())
            prefs.put(Prefs.CF_KEY_ID, b.editCfKey.text.toString().trim())
            prefs.put(Prefs.CF_TOKEN, b.editCfToken.text.toString().trim())
            prefs.put(Prefs.FORCE_RELAY, if (b.chkForceRelay.isChecked) "1" else "0")
            com.example.remotectl.widget.RemoteWidgetProvider.updateAll(this)
            cachedIce = null // 새로 입력한 값(TURN 등)으로 다시 받도록
            start(url, code)
        }

        b.btnBack.setOnClickListener { sendInput(InputCodec.key(0)) }
        b.btnHome.setOnClickListener { sendInput(InputCodec.key(1)) }
        b.btnRecents.setOnClickListener { sendInput(InputCodec.key(2)) }
        b.btnVolUp.setOnClickListener { sendInput(InputCodec.key(3)) }
        b.btnVolDown.setOnClickListener { sendInput(InputCodec.key(4)) }
        b.btnLog.setOnClickListener {
            val ok = AppLog.copyToClipboard(this)
            toast(if (ok) "로그를 복사했습니다. 대화창에 붙여넣으세요" else "복사 실패")
        }
        b.btnPower.setOnClickListener {
            if (remoteTrack == null) { toast("먼저 연결한 뒤 사용하세요"); return@setOnClickListener }
            sendInput(InputCodec.key(5)); toast("화면 끄기/켜기")
        }
        b.btnPower.setOnLongClickListener {
            if (remoteTrack == null) { toast("먼저 연결한 뒤 사용하세요"); return@setOnLongClickListener true }
            sendInput(InputCodec.key(6)); toast("전원 메뉴 (Android 12 이상)"); true
        }
        b.btnReconnect.setOnClickListener {
            if (prefs.has(Prefs.NET_URL) && prefs.has(Prefs.NET_CODE) && prefs.has(Prefs.NET_PIN)) {
                toast("재연결 중…"); autoReconnect()
            }
        }

        qualityIndex = (prefs.get(Prefs.QUALITY_INDEX).toIntOrNull()
            ?: RtcConfig.DEFAULT_QUALITY_INDEX).coerceIn(0, RtcConfig.QUALITIES.size - 1)
        updateQualityButton()
        loadCrop()   // 저장해둔 영역 설정 복원(앱을 나갔다 와도 유지)
        loadZoom()   // 저장해둔 핀치 줌 비율 복원
        b.btnQuality.setOnLongClickListener {
            debugOn = !debugOn
            b.txtDebug.visibility = if (debugOn) View.VISIBLE else View.GONE
            mainHandler.removeCallbacks(debugRunnable)   // 중복 루프 방지
            if (debugOn) mainHandler.post(debugRunnable)
            toast(if (debugOn) "진단 표시 켜짐" else "진단 표시 꺼짐")
            true
        }
        b.btnQuality.setOnClickListener {
            qualityIndex = (qualityIndex + 1) % RtcConfig.QUALITIES.size
            prefs.put(Prefs.QUALITY_INDEX, qualityIndex.toString())
            updateQualityButton()
            sendQuality()
            toast("화질: ${RtcConfig.QUALITIES[qualityIndex].name}")
        }

        setupTouch()
        setupKeyboard()
        setupRegion()

        // 탭하면 입력창 보기(바로연결 화면에서 설정으로)
        b.txtConnecting.setOnClickListener { showForm() }

        // 바로 연결 여부: 위젯/바로가기로 들어왔거나, 직전에 조종 중이었으면.
        // 실제 접속은 onResume 에서 한 번만 수행(이중 연결 방지). 여기선 화면만 준비.
        val autoFromIntent = intent?.getBooleanExtra(EXTRA_AUTOCONNECT, false) == true
        pendingAuto = hasSaved && (autoFromIntent || prefs.get(Prefs.SESSION_ACTIVE) == "1")
        if (pendingAuto) showConnecting()
    }

    private var pendingAuto = false
    private var relayMode = false

    // 이미 실행 중일 때 위젯을 다시 누르면 → 재접속 예약(onResume 에서 수행)
    override fun onNewIntent(newIntent: android.content.Intent) {
        super.onNewIntent(newIntent)
        setIntent(newIntent)
        if (newIntent.getBooleanExtra(EXTRA_AUTOCONNECT, false)) pendingAuto = true
    }

    /** 입력창 숨기고 "연결 중…" 화면 표시 (바로연결) */
    private fun showConnecting() {
        b.overlayConnect.visibility = View.GONE
        b.txtConnecting.visibility = View.VISIBLE
        b.txtConnecting.text = "연결 중…"
    }

    /** 연결중 화면 숨김 (영상 도착) */
    private fun hideConnecting() {
        b.txtConnecting.visibility = View.GONE
    }

    /** 입력창 보이기 (실패/설정 필요) */
    private fun showForm() {
        b.txtConnecting.visibility = View.GONE
        b.overlayConnect.visibility = View.VISIBLE
    }

    /** ICE 가 끊기면 delay 후 자동 복구(재연결). 그 전에 다시 연결되면 취소됨. */
    private fun scheduleRecovery(delayMs: Long) {
        mainHandler.removeCallbacks(recoveryRunnable)
        mainHandler.postDelayed(recoveryRunnable, delayMs)
    }

    /** 저장된 값으로 연결을 다시 맺는다(끊김 자동 복구). 너무 잦은 재연결은 막는다. */
    private fun recoverConnection() {
        if (isFinishing || isDestroyed) return
        AppLog.log("조종", "자동 복구 시도 (ICE=${pc?.iceConnectionState()})")
        // 이미 다시 연결돼 있으면(스스로 복구됨) 아무것도 하지 않음
        if (pc?.iceConnectionState() == PeerConnection.IceConnectionState.CONNECTED ||
            pc?.iceConnectionState() == PeerConnection.IceConnectionState.COMPLETED) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastRecovery < 12_000) { scheduleRecovery(12_000 - (now - lastRecovery)); return }
        lastRecovery = now
        val url = b.editUrl.text.toString().trim()
        val code = b.editCode.text.toString().trim()
        pin = b.editPin.text.toString().trim()
        if (url.isBlank() || code.isBlank() || pin.isBlank()) return
        b.txtStatus.text = "재연결 중…"
        disconnect()
        start(url, code)
    }

    /** 진단: 연결 경로/전송량/fps/끊김을 화면에 표시 */
    private fun updateDebug() {
        val p = pc
        val ice = p?.iceConnectionState()?.name ?: "-"
        if (p == null) { b.txtDebug.text = "ICE:$ice"; return }
        p.getStats { report ->
            try {
                val stats = report.statsMap
                var path = "?"; var relaySrv = ""
                var kbps = 0L; var fps = 0.0; var res = ""; var loss = 0L; var freeze = 0L
                for (s in stats.values) {
                    when (s.type) {
                        "transport" -> {
                            val pair = stats[s.members["selectedCandidatePairId"] as? String ?: ""]
                            if (pair != null) {
                                val lc = stats[pair.members["localCandidateId"] as? String ?: ""]
                                val rc = stats[pair.members["remoteCandidateId"] as? String ?: ""]
                                val lt = lc?.members?.get("candidateType") ?: "?"
                                val rt = rc?.members?.get("candidateType") ?: "?"
                                path = "$lt/$rt"
                                val addr = (rc?.members?.get("address") ?: rc?.members?.get("ip") ?: "") as? String ?: ""
                                relaySrv = addr
                            }
                            val tb = (s.members["bytesReceived"] as? Number)?.toLong() ?: 0L
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (dbgLastTime > 0 && now > dbgLastTime)
                                kbps = (tb - dbgLastBytes) * 8 / (now - dbgLastTime)
                            dbgLastBytes = tb; dbgLastTime = now
                        }
                        "inbound-rtp" -> if (s.members["kind"] == "video" || s.members["mediaType"] == "video") {
                            fps = (s.members["framesPerSecond"] as? Number)?.toDouble() ?: 0.0
                            val w = (s.members["frameWidth"] as? Number)?.toInt() ?: 0
                            val h = (s.members["frameHeight"] as? Number)?.toInt() ?: 0
                            res = "${w}x${h}"
                            loss = (s.members["packetsLost"] as? Number)?.toLong() ?: 0L
                            freeze = (s.members["freezeCount"] as? Number)?.toLong() ?: 0L
                        }
                    }
                }
                val srv = if (relaySrv.isNotBlank()) " @${relaySrv}" else ""
                val sig = signaling?.connectCount ?: 0
                val line = "ICE:$ice  경로:$path$srv\nCF:$cfStatus 신호:${sig}회  ${kbps}kbps ${"%.0f".format(fps)}fps $res\n손실:$loss 끊김:$freeze ${if (path.contains("relay")) "(중계)" else "(직접)"}"
                runOnUiThread { if (debugOn) b.txtDebug.text = line }
            } catch (e: Exception) {
                runOnUiThread { if (debugOn) b.txtDebug.text = "stats err: ${e.message}" }
            }
        }
    }

    /** 연결 통계에서 받은 바이트를 읽어, TURN 중계 중일 때만 월 사용량에 더한다. */
    private fun pollUsage() {
        val p = pc ?: return
        p.getStats { report ->
            try {
                val stats = report.statsMap
                var total = 0L
                var relayCount = 0      // 선택된 경로에서 relay(중계) 후보 개수 (0/1/2)
                var pairKnown = false
                for (s in stats.values) {
                    if (s.type != "transport") continue
                    total += (s.members["bytesReceived"] as? Number)?.toLong() ?: 0L
                    val pair = stats[s.members["selectedCandidatePairId"] as? String ?: ""] ?: continue
                    pairKnown = true
                    for (key in listOf("localCandidateId", "remoteCandidateId")) {
                        val cand = stats[pair.members[key] as? String ?: ""] ?: continue
                        if (cand.members["candidateType"] == "relay") relayCount++
                    }
                }
                val delta = total - lastTransportBytes
                lastTransportBytes = total
                // Cloudflare 과금은 중계를 거친 횟수만큼 발생.
                // relay/relay(양쪽 중계)면 약 2배, 한쪽만이면 1배로 보수적으로 집계.
                val relayed = relayCount > 0 || !pairKnown
                val factor = if (relayCount >= 2 || !pairKnown) 2 else 1
                if (delta > 0 && relayed) {
                    UsageMeter.add(prefs, delta * factor)
                    if (UsageMeter.isOver(prefs)) runOnUiThread { stopForUsageLimit() }
                }
            } catch (e: Exception) {
                Log.w(TAG, "stats: ${e.message}")
            }
        }
    }

    private fun stopForUsageLimit() {
        if (isFinishing || isDestroyed) return
        mainHandler.removeCallbacks(recoveryRunnable)
        reconnectOnResume = false
        connecting = false
        prefs.put(Prefs.SESSION_ACTIVE, "0")
        disconnect()
        showForm()
        b.txtUsage.text = UsageMeter.label(prefs)
        b.txtStatus.text = "이번 달 중계 사용량 상한(900GB)에 도달해 접속을 멈췄습니다. 다음 달에 다시 쓸 수 있습니다."
    }

    /** A가 셀룰러(LTE/5G)에 있나? → 그러면 중계 필요. 와이파이면 직접 연결 선호. */
    private fun isCellular(): Boolean {
        return try {
            val cm = getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val nc = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
        } catch (e: Exception) { false }
    }

    private fun start(url: String, code: String) {
        if (factory == null) return
        AppLog.log("조종", "접속 시작 (서버=${url.substringAfter("://").substringBefore("/")})")
        mainHandler.removeCallbacks(recoveryRunnable)
        if (prefs.has(Prefs.CF_KEY_ID) && UsageMeter.isOver(prefs)) {
            showForm()
            b.txtUsage.text = UsageMeter.label(prefs)
            b.txtStatus.text = "이번 달 중계 사용량 상한(900GB)에 도달해 접속할 수 없습니다. 다음 달에 다시 쓸 수 있습니다."
            return
        }
        offerSent = false
        connecting = true
        mainHandler.removeCallbacks(connectTimeout)
        mainHandler.postDelayed(connectTimeout, 30_000)
        setStatus("연결 중…")

        val cfKey = prefs.get(Prefs.CF_KEY_ID).ifBlank { null }
        val cfToken = prefs.get(Prefs.CF_TOKEN).ifBlank { null }
        val turnUrl = b.editTurnUrl.text.toString().trim().ifBlank { null }
        val turnUser = b.editTurnUser.text.toString().trim().ifBlank { null }
        val turnCred = b.editTurnCred.text.toString().trim().ifBlank { null }
        // 캐시된 ICE(이미 받아둔 Cloudflare 자격증명)가 있으면 재사용 → 재연결이 빠름
        val reuse = cachedIce
        if (reuse != null && reuse.isNotEmpty()) {
            continueConnect(url, code, reuse)
            return
        }
        if (cfKey != null) setStatus("TURN 자격증명 받는 중…")
        kotlin.concurrent.thread {
            // LTE/5G 또는 '중계 강제' 일 때는 TURN 을 TCP/TLS 로 (UDP 중계가 LTE 에서 끊김)
            val tcpRelay = b.chkForceRelay.isChecked || isCellular()
            val ice = RtcConfig.buildIceServers(cfKey, cfToken, turnUrl, turnUser, turnCred, tcpRelay)
            cfStatus = if (cfKey != null) CloudflareTurn.lastResult else "미설정"
            // 중계(relay) 후보를 쓸 수 있는가: Cloudflare 발급 성공 또는 직접 TURN 입력
            relayAvailable = cfStatus.startsWith("OK") || turnUrl != null
            if (ice.isNotEmpty()) cachedIce = ice
            runOnUiThread { if (!isFinishing && !isDestroyed) continueConnect(url, code, ice) }
        }
    }

    private fun continueConnect(url: String, code: String, ice: List<PeerConnection.IceServer>) {
        if (factory == null) return
        // 새 연결을 만들기 전 이전 것을 완전히 해제(안 하면 재접속마다 누적).
        try { signaling?.close() } catch (_: Exception) {}   // 옛 웹소켓+스케줄러 스레드 종료
        signaling = null
        try { remoteTrack?.removeSink(b.renderer) } catch (_: Exception) {}
        remoteTrack = null
        try { dataChannel?.dispose() } catch (_: Exception) {}
        dataChannel = null
        try { pc?.close() } catch (_: Exception) {}
        try { pc?.dispose() } catch (_: Exception) {}
        pc = null
        lastTransportBytes = 0L
        mainHandler.removeCallbacks(statsRunnable)
        mainHandler.postDelayed(statsRunnable, 5000)
        val rtcConfig = PeerConnection.RTCConfiguration(ice).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            // 자동: 같은 와이파이(셀룰러 아님)면 직접 연결(ALL), LTE면 중계(RELAY).
            // 사용자가 '중계 강제'를 켜면 항상 중계.
            val wantRelay = b.chkForceRelay.isChecked || isCellular()
            relayMode = wantRelay && relayAvailable
            if (relayMode) {
                iceTransportsType = PeerConnection.IceTransportsType.RELAY
            } else if (wantRelay && !relayAvailable) {
                runOnUiThread { toast("Cloudflare TURN 실패: $cfStatus — 직접 연결로 시도") }
            }
        }
        pc = factory!!.createPeerConnection(rtcConfig, object : PcObserver() {
            override fun onIceCandidate(c: IceCandidate) {
                signaling?.sendCandidate(c.sdp, c.sdpMid, c.sdpMLineIndex)
            }
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                AppLog.log("조종", "ICE 상태: $state")
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        mainHandler.removeCallbacks(recoveryRunnable) // 복구 예약 취소
                        runOnUiThread { if (remoteTrack != null) b.txtStatus.text = "영상 수신 중" }
                    }
                    PeerConnection.IceConnectionState.DISCONNECTED -> {
                        // 잠깐 불안정이면 스스로 복구되므로 4초 기다렸다 안 돌아오면 재연결(멈춤 시간 단축)
                        runOnUiThread { b.txtStatus.text = "연결 불안정…" }
                        scheduleRecovery(4000)
                    }
                    PeerConnection.IceConnectionState.FAILED,
                    PeerConnection.IceConnectionState.CLOSED ->
                        scheduleRecovery(1500) // 실패 — 빠르게 재연결
                    else -> {}
                }
            }
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                val track = receiver?.track()
                AppLog.log("조종", "영상 트랙 수신")
                if (track is VideoTrack) {
                    try { remoteTrack?.removeSink(b.renderer) } catch (_: Exception) {}  // 옛 sink 중복 방지
                    remoteTrack = track
                    connecting = false
                    mainHandler.removeCallbacks(connectTimeout)
                    prefs.put(Prefs.SESSION_ACTIVE, "1")
                    runOnUiThread {
                        track.addSink(b.renderer)
                        b.overlayConnect.visibility = View.GONE
                        hideConnecting()
                        b.txtStatus.text = "연결됨"
                    }
                }
            }
            override fun onTrack(transceiver: RtpTransceiver?) {
                val track = transceiver?.receiver?.track()
                if (track is VideoTrack && remoteTrack == null) {
                    remoteTrack = track
                    runOnUiThread { track.addSink(b.renderer); b.overlayConnect.visibility = View.GONE; hideConnecting() }
                }
            }
            // host 가 만든 입력용 데이터채널 수신 → 이 채널로 입력을 보낸다
            override fun onDataChannel(dc: DataChannel) {
                dataChannel = dc
                // 채널이 '열리는 순간' 화질·영역 설정을 보낸다. (영상이 먼저 나오고 채널이 늦게 열리면
                // 첫 영상 0.5초 뒤 보내던 설정이 버려져서, 그 접속 내내 PC 기본값으로 보내지는 문제가 있었다)
                dc.registerObserver(object : DataChannel.Observer {
                    override fun onBufferedAmountChange(previousAmount: Long) {}
                    override fun onStateChange() {
                        if (dc.state() == DataChannel.State.OPEN) {
                            mainHandler.post { sendQuality(); sendCropSync() }
                        }
                    }
                    override fun onMessage(buffer: DataChannel.Buffer?) {
                        try {
                            val bb = buffer?.data ?: return
                            val by = ByteArray(bb.remaining()); bb.get(by)
                            val o = org.json.JSONObject(String(by, Charsets.UTF_8))
                            if (o.optString("t") == "screen") {
                                val on = o.optBoolean("on", true)
                                AppLog.log("조종", "상대 화면 ${if (on) "켜짐" else "꺼짐"}")
                                runOnUiThread { hostScreenOn = on; updateHostScreenBadge() }
                            }
                        } catch (_: Exception) {}
                    }
                })
                if (dc.state() == DataChannel.State.OPEN) {
                    mainHandler.post { sendQuality(); sendCropSync() }
                }
            }
        })

        signaling = SignalingClient(url, code, "client", object : SignalingClient.Listener {
            override fun onConnected() { setStatus("서버 연결됨, 상대 대기…") }
            override fun onPeerJoined() {
                // 상대(host)가 있으면 PIN 전송 → host 가 검증 후 offer 를 보냄
                if (!offerSent) {
                    offerSent = true; gotOffer = false; authTries = 1
                    signaling?.sendAuth(pin, relayMode)
                    scheduleAuthRetry()
                }
            }
            override fun onPeerLeft() {
                offerSent = false // 상대(B)가 돌아오면 다시 인증하도록
                setStatus("상대 대기…")
            }
            override fun onClosed() {}
            override fun onError(message: String) { setStatus("오류: $message") }
            override fun onAuth(pin: String, relay: Boolean) {}  // client 는 PIN 을 보내는 쪽
            override fun onAuthFail() {
                connecting = false
                prefs.put(Prefs.SESSION_ACTIVE, "0")
                runOnUiThread { showForm(); b.txtStatus.text = "PIN이 올바르지 않습니다" }
                try { signaling?.close() } catch (_: Exception) {}
            }

            // host 가 보낸 offer 를 받아 answer 생성
            override fun onOffer(sdp: String) {
                gotOffer = true
                val p = pc ?: return
                p.setRemoteDescription(object : SdpObserverAdapter() {
                    override fun onSetSuccess() {
                        p.createAnswer(object : SdpObserverAdapter() {
                            override fun onCreateSuccess(desc: SessionDescription) {
                                p.setLocalDescription(SdpObserverAdapter(), desc)
                                signaling?.sendAnswer(desc.description)
                            }
                        }, MediaConstraints())
                    }
                }, SessionDescription(SessionDescription.Type.OFFER, sdp))
            }
            override fun onAnswer(sdp: String) {} // client 는 answer 를 보내는 쪽
            override fun onCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int) {
                pc?.addIceCandidate(IceCandidate(sdpMid, sdpMLineIndex, candidate))
            }
        })
        signaling!!.connect()
    }

    private fun fitRenderer(vw: Int, vh: Int) {
        val container = b.rendererContainer
        container.post {
            val cw = container.width.toFloat(); val ch = container.height.toFloat()
            if (cw == 0f || ch == 0f || vw == 0 || vh == 0) return@post
            // 전체가 다 보이게(비율 유지, 잘림 없음). 가로로 넓은 PC 화면도 안 잘린다.
            // 남는 쪽은 검은 여백. (가로/세로 중 더 빡빡한 쪽에 맞춤 = contain)
            val scale = minOf(cw / vw, ch / vh)
            val lp = b.renderer.layoutParams as FrameLayout.LayoutParams
            lp.width = (vw * scale).toInt(); lp.height = (vh * scale).toInt()
            lp.gravity = android.view.Gravity.CENTER
            b.renderer.layoutParams = lp
            clampPan(); applyZoom()   // 저장된 줌 비율을 새 크기에 맞춰 유지(초기화하지 않음)
        }
    }

    // ---- 터치 → 데이터 채널 / 핀치 줌 ----
    private var downX = 0f; private var downY = 0f; private var downTime = 0L
    // 화면 확대(두 손가락). 조종 좌표는 뷰의 로컬 좌표라 확대해도 정확히 매핑됨.
    private var zoom = 1f
    private var zTransX = 0f
    private var zTransY = 0f
    // 손가락이 만든 '목표' 값. 화면에 보이는 값(zoom/zTrans)은 프레임마다 목표로 부드럽게 따라간다(떨림 완화).
    private var zoomT = 1f
    private var zTransXT = 0f
    private var zTransYT = 0f
    private var zoomAnimating = false
    private val zoomFrame = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val dz = zoomT - zoom; val dx = zTransXT - zTransX; val dy = zTransYT - zTransY
            if (abs(dz) < 0.002f && abs(dx) < 0.5f && abs(dy) < 0.5f) {
                zoom = zoomT; zTransX = zTransXT; zTransY = zTransYT
                clampPan(); applyZoom(); zoomAnimating = false
                return
            }
            zoom += dz * 0.5f; zTransX += dx * 0.5f; zTransY += dy * 0.5f
            clampPan(); applyZoom()
            android.view.Choreographer.getInstance().postFrameCallback(this)
        }
    }
    private fun kickZoom() {
        if (!zoomAnimating) { zoomAnimating = true; android.view.Choreographer.getInstance().postFrameCallback(zoomFrame) }
    }
    private fun clampTarget() {
        val w = b.renderer.width.toFloat(); val h = b.renderer.height.toFloat()
        val maxX = w * (zoomT - 1f) / 2f; val maxY = h * (zoomT - 1f) / 2f
        zTransXT = zTransXT.coerceIn(-maxX, maxX); zTransYT = zTransYT.coerceIn(-maxY, maxY)
    }
    private var multiTouch = false
    private var lastRawX = 0f
    private var lastRawY = 0f
    private lateinit var scaleDetector: android.view.ScaleGestureDetector

    // ---- 스마트 줌: 확대해서 보고 있는 부분만 PC 가 원본 해상도로 잘라 보낸다(글자가 선명) ----
    private var pendingZoomReset = false
    private var cropSentAt = 0L
    private val commitRunnable = Runnable { commitZoomToCrop() }
    private var gestureScale = 1f
    private var gesturePanX = 0f
    private var gesturePanY = 0f

    private fun isFullCrop() = curCrop[2] >= 0.999f && curCrop[3] >= 0.999f

    /** 두 손가락 제스처가 끝났을 때: 확대했으면(잠깐 기다렸다가) 보이는 부분을 PC 에 요청, 확대 없이 끌었으면 영역 이동. */
    private fun onZoomGestureEnd() {
        if (remoteTrack == null) return
        mainHandler.removeCallbacks(commitRunnable)
        if (zoomT >= 1.4f) {
            if (!pendingZoomReset) mainHandler.postDelayed(commitRunnable, 500)   // 계속 만지는 중이면(새 제스처) 취소됨
            return
        }
        val rw = b.renderer.width.toFloat(); val rh = b.renderer.height.toFloat()
        if (rw <= 0f || rh <= 0f) return
        if (zoomT <= 1.01f && !isFullCrop() && gestureScale in 0.9f..1.1f &&
            (abs(gesturePanX) > 60f || abs(gesturePanY) > 60f)) {      // 두 손가락 끌기 = 영역 이동
            curCrop[0] = (curCrop[0] - gesturePanX / rw * curCrop[2]).coerceIn(0f, 1f - curCrop[2])
            curCrop[1] = (curCrop[1] - gesturePanY / rh * curCrop[3]).coerceIn(0f, 1f - curCrop[3])
            saveCrop()
            sendInput(InputCodec.crop(curCrop[0], curCrop[1], curCrop[2], curCrop[3]))
        }
    }

    /** 지금 화면에 보이는 부분을 계산해 PC 에 그 영역만 원본 해상도로 보내 달라고 요청. */
    private fun commitZoomToCrop() {
        if (remoteTrack == null || zoomT < 1.4f || multiTouch) return
        zoom = zoomT; zTransX = zTransXT; zTransY = zTransYT; applyZoom()   // 애니메이션 중이면 목표값으로 확정
        val rw = b.renderer.width.toFloat(); val rh = b.renderer.height.toFloat()
        if (rw <= 0f || rh <= 0f) return
        val container = b.rendererContainer
        val cw = container.width.toFloat(); val ch = container.height.toFloat()
        val left = b.renderer.left.toFloat(); val top = b.renderer.top.toFloat()
        fun nx(sx: Float) = ((rw / 2f + (sx - left - zTransX - rw / 2f) / zoom) / rw).coerceIn(0f, 1f)
        fun ny(sy: Float) = ((rh / 2f + (sy - top - zTransY - rh / 2f) / zoom) / rh).coerceIn(0f, 1f)
        val x0 = nx(0f); val x1 = nx(cw); val y0 = ny(0f); val y1 = ny(ch)
        val w = x1 - x0; val h = y1 - y0
        if (w < 0.06f || h < 0.06f) return
        curCrop[0] = (curCrop[0] + x0 * curCrop[2]).coerceIn(0f, 1f)
        curCrop[1] = (curCrop[1] + y0 * curCrop[3]).coerceIn(0f, 1f)
        curCrop[2] = (w * curCrop[2]).coerceIn(0.02f, 1f)
        curCrop[3] = (h * curCrop[3]).coerceIn(0.02f, 1f)
        saveCrop()
        cropSentAt = System.currentTimeMillis()
        pendingZoomReset = true
        sendInput(InputCodec.crop(curCrop[0], curCrop[1], curCrop[2], curCrop[3]))
        // 새 영역 영상이 도착하면 확대를 풀고, 안 오면 1.5초 뒤에 푼다.
        mainHandler.postDelayed({ if (pendingZoomReset) { pendingZoomReset = false; resetZoom() } }, 1500)
    }

    private fun applyZoom() {
        b.renderer.scaleX = zoom; b.renderer.scaleY = zoom
        // 정수 픽셀로 맞춰 미세 떨림(서브픽셀 이동)을 막는다
        b.renderer.translationX = Math.round(zTransX).toFloat(); b.renderer.translationY = Math.round(zTransY).toFloat()
    }

    private fun clampPan() {
        val w = b.renderer.width.toFloat(); val h = b.renderer.height.toFloat()
        val maxX = w * (zoom - 1f) / 2f; val maxY = h * (zoom - 1f) / 2f
        zTransX = zTransX.coerceIn(-maxX, maxX); zTransY = zTransY.coerceIn(-maxY, maxY)
    }

    private fun resetZoom() { zoom = 1f; zTransX = 0f; zTransY = 0f; zoomT = 1f; zTransXT = 0f; zTransYT = 0f; applyZoom(); saveZoom() }

    private fun saveZoom() { prefs.put(Prefs.ZOOM, "$zoomT,$zTransXT,$zTransYT") }

    private fun loadZoom() {
        val p = prefs.get(Prefs.ZOOM).split(",")
        if (p.size == 3) {
            val z = p[0].toFloatOrNull(); val tx = p[1].toFloatOrNull(); val ty = p[2].toFloatOrNull()
            if (z != null && tx != null && ty != null) {
                zoom = z.coerceIn(1f, 5f); zTransX = tx; zTransY = ty; zoomT = zoom; zTransXT = tx; zTransYT = ty
                applyZoom()   // 크기는 아직 없을 수 있어 pan 클램프는 다음 프레임(fitRenderer)에서
            }
        }
    }

    private fun centroidX(e: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until e.pointerCount) sum += e.getX(i) + (e.rawX - e.getX(0))
        return sum / e.pointerCount
    }

    private fun centroidY(e: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until e.pointerCount) sum += e.getY(i) + (e.rawY - e.getY(0))
        return sum / e.pointerCount
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouch() {
        scaleDetector = android.view.ScaleGestureDetector(this,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
                    gestureScale *= d.scaleFactor
                    mainHandler.removeCallbacks(commitRunnable)
                    zoomT = (zoomT * d.scaleFactor).coerceIn(1f, 5f)
                    if (zoomT <= 1.01f) { zoomT = 1f; zTransXT = 0f; zTransYT = 0f }
                    clampTarget(); kickZoom()
                    return true
                }
            })
        b.renderer.setOnTouchListener { v, e ->
            // 확대 감지기에는 '화면 기준' 좌표를 넘긴다. 이 뷰는 확대/이동되는 중이라 뷰 기준 좌표를 쓰면
            // 확대할 때마다 좌표가 바뀌는 되먹임이 생겨 화면이 떨린다.
            val se = MotionEvent.obtain(e)
            se.offsetLocation(e.rawX - e.getX(0), e.rawY - e.getY(0))
            scaleDetector.onTouchEvent(se)
            se.recycle()
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = (e.getX(0) / v.width).coerceIn(0f, 1f)
                    downY = (e.getY(0) / v.height).coerceIn(0f, 1f)
                    downTime = System.currentTimeMillis()
                    lastRawX = e.rawX; lastRawY = e.rawY
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    mainHandler.removeCallbacks(commitRunnable)
                    if (!multiTouch) { gestureScale = 1f; gesturePanX = 0f; gesturePanY = 0f }
                    multiTouch = true                 // 두 손가락 = 줌/이동(조종 안 함)
                    lastRawX = centroidX(e); lastRawY = centroidY(e)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (e.pointerCount >= 2) {
                        val cx = centroidX(e); val cy = centroidY(e)   // 두 손가락의 가운데 점 기준으로 이동
                        if (zoomT > 1f) {
                            zTransXT += cx - lastRawX; zTransYT += cy - lastRawY
                            clampTarget(); kickZoom()
                        } else if (!scaleDetector.isInProgress) {
                            gesturePanX += cx - lastRawX; gesturePanY += cy - lastRawY
                        }
                        lastRawX = cx; lastRawY = cy
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (!multiTouch) {
                        val nx = (e.getX(0) / v.width).coerceIn(0f, 1f)
                        val ny = (e.getY(0) / v.height).coerceIn(0f, 1f)
                        val dt = (System.currentTimeMillis() - downTime).toInt()
                        val moved = abs(nx - downX) > 0.02f || abs(ny - downY) > 0.02f
                        when {
                            moved -> sendInput(InputCodec.swipe(downX, downY, nx, ny, dt.coerceIn(60, 2000)))
                            dt > 500 -> sendInput(InputCodec.longPress(downX, downY))
                            else -> sendInput(InputCodec.tap(nx, ny))
                        }
                    } else {
                        saveZoom()   // 줌/이동 제스처가 끝나면 비율 저장(앱 재시작해도 유지)
                        onZoomGestureEnd()
                    }
                    multiTouch = false
                }
                MotionEvent.ACTION_CANCEL -> { if (multiTouch) saveZoom(); multiTouch = false }
            }
            true
        }
    }

    // ---- 키보드(PC 호스트용 글자 입력) ----
    // 숨은 EditText 에 입력된 글자를 데이터채널로 보낸다. 항상 보이지 않는 placeholder 한 글자를
    // 유지해, 빈 칸에서 백스페이스를 눌러도(=placeholder 삭제) 백스페이스로 감지한다.
    private val kbdPlaceholder = "​"   // zero-width space
    private var kbdGuard = false

    private fun resetKbd() {
        kbdGuard = true
        b.editKbd.setText(kbdPlaceholder)
        b.editKbd.setSelection(kbdPlaceholder.length)
        kbdGuard = false
    }

    private fun setupKeyboard() {
        resetKbd()
        b.editKbd.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b4: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable) {
                if (kbdGuard) return
                val cur = s.toString()
                when {
                    cur.length > kbdPlaceholder.length -> {
                        val typed = cur.substring(kbdPlaceholder.length)
                        if (typed.isNotEmpty()) sendInput(InputCodec.text(typed))
                        resetKbd()
                    }
                    cur.isEmpty() -> {               // placeholder 까지 지워짐 = 백스페이스
                        sendInput(InputCodec.vkey("back"))
                        resetKbd()
                    }
                }
            }
        })
        // 전송/엔터 키 → PC 에 Enter
        b.editKbd.setOnEditorActionListener { _, _, _ ->
            sendInput(InputCodec.vkey("enter")); true
        }
        b.btnKeyboard.setOnClickListener {
            if (remoteTrack == null) { toast("먼저 연결한 뒤 사용하세요"); return@setOnClickListener }
            resetKbd()
            b.editKbd.requestFocus()
            val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(b.editKbd, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            toast("자판: 글자를 입력하면 PC에 전달됩니다")
        }
    }

    // ---- 영역 선택(호스트 크롭) ----
    private fun setupRegion() {
        b.btnRegion.setOnClickListener {
            if (remoteTrack == null) { toast("먼저 연결한 뒤 사용하세요"); return@setOnClickListener }
            b.selectionOverlay.active = true
            b.selectionOverlay.visibility = View.VISIBLE
            b.regionBar.visibility = View.VISIBLE
            toast("보고 싶은 영역을 드래그한 뒤 '적용'")
        }
        b.btnRegionCancel.setOnClickListener { exitRegion() }
        b.btnRegionFavSave.setOnClickListener {
            // 드래그로 고른 영역이 있으면 먼저 적용한 뒤 저장
            if (b.selectionOverlay.getSelection() != null) b.btnRegionApply.performClick()
            addFavorite()
        }
        b.btnRegionFavList.setOnClickListener { showFavorites() }
        b.btnRegion.setOnLongClickListener { showFavorites(); true }   // 영역 버튼을 길게 누르면 바로 즐겨찾기 목록
        b.btnRegionFull.setOnClickListener {
            curCrop[0] = 0f; curCrop[1] = 0f; curCrop[2] = 1f; curCrop[3] = 1f
            saveCrop()
            sendInput(InputCodec.crop(0f, 0f, 1f, 1f))
            resetZoom()
            exitRegion(); toast("전체 화면")
        }
        b.btnRegionApply.setOnClickListener {
            val sel = b.selectionOverlay.getSelection()
            if (sel == null) { toast("영역을 드래그하세요"); return@setOnClickListener }
            val rw = b.renderer.width.toFloat(); val rh = b.renderer.height.toFloat()
            if (rw <= 0f || rh <= 0f) { toast("잠시 후 다시 시도"); return@setOnClickListener }
            // 오버레이(컨테이너) 좌표 → 렌더러(영상) 0~1. 핀치 줌(scale/translation, 중심 피벗)까지 역산.
            val left = b.renderer.left.toFloat(); val top = b.renderer.top.toFloat()
            fun normX(sx: Float) = ((rw / 2f + (sx - left - zTransX - rw / 2f) / zoom) / rw).coerceIn(0f, 1f)
            fun normY(sy: Float) = ((rh / 2f + (sy - top - zTransY - rh / 2f) / zoom) / rh).coerceIn(0f, 1f)
            val nx = normX(sel.left); val ny = normY(sel.top)
            val nx2 = normX(sel.right); val ny2 = normY(sel.bottom)
            val sw = nx2 - nx; val sh = ny2 - ny
            if (sw < 0.03f || sh < 0.03f) { toast("영역이 너무 작아요"); return@setOnClickListener }
            // 지금 크롭과 합성 → 전체 화면 기준 절대 좌표
            val ax = curCrop[0] + nx * curCrop[2]
            val ay = curCrop[1] + ny * curCrop[3]
            val aw = sw * curCrop[2]
            val ah = sh * curCrop[3]
            curCrop[0] = ax; curCrop[1] = ay; curCrop[2] = aw; curCrop[3] = ah
            saveCrop()
            sendInput(InputCodec.crop(ax, ay, aw, ah))
            resetZoom()
            exitRegion(); toast("선택한 영역만 표시")
        }
    }

    // ---- 즐겨찾기 영역: 이름을 붙여 여러 개 저장해 두고 한 번에 불러온다 ----
    private fun loadFavs(): MutableList<Pair<String, FloatArray>> {
        val out = mutableListOf<Pair<String, FloatArray>>()
        for (line in prefs.get(Prefs.FAV_REGIONS).split("\n")) {
            val t = line.split("\t")
            if (t.size != 2) continue
            val v = t[1].split(",").mapNotNull { it.toFloatOrNull() }
            if (v.size == 4) out.add(t[0] to floatArrayOf(v[0], v[1], v[2], v[3]))
        }
        return out
    }

    private fun saveFavs(list: List<Pair<String, FloatArray>>) {
        prefs.put(Prefs.FAV_REGIONS, list.joinToString("\n") { (n, v) -> "${n.replace("\t", " ").replace("\n", " ")}\t${v.joinToString(",")}" })
    }

    private fun applyCrop(v: FloatArray) {
        curCrop[0] = v[0].coerceIn(0f, 1f); curCrop[1] = v[1].coerceIn(0f, 1f)
        curCrop[2] = v[2].coerceIn(0.02f, 1f); curCrop[3] = v[3].coerceIn(0.02f, 1f)
        saveCrop()
        sendInput(InputCodec.crop(curCrop[0], curCrop[1], curCrop[2], curCrop[3]))
        resetZoom()
    }

    /** 지금 보고 있는 영역을 즐겨찾기로 저장(이름 입력). */
    private fun addFavorite() {
        if (isFullCrop()) { toast("먼저 영역을 선택(또는 확대)해서 보고 싶은 부분만 표시한 뒤 저장하세요"); return }
        val list = loadFavs()
        val input = android.widget.EditText(this).apply {
            setText("영역 ${list.size + 1}"); setSelectAllOnFocus(true); setSingleLine()
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("즐겨찾기 이름")
            .setView(input)
            .setPositiveButton("저장") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "영역 ${list.size + 1}" }
                list.add(name to curCrop.copyOf())
                saveFavs(list)
                toast("★ '$name' 저장됨")
            }
            .setNegativeButton("취소", null)
            .show()
    }

    /** 즐겨찾기 목록: 누르면 그 영역으로 이동, 길게 누르면 삭제. */
    private fun showFavorites() {
        if (remoteTrack == null) { toast("먼저 연결한 뒤 사용하세요"); return }
        val list = loadFavs()
        val names = (listOf("전체 화면") + list.map { "★ " + it.first }).toTypedArray()
        val dlg = android.app.AlertDialog.Builder(this)
            .setTitle("즐겨찾기 영역 (길게 누르면 삭제)")
            .setItems(names) { _, which ->
                if (which == 0) applyCrop(floatArrayOf(0f, 0f, 1f, 1f))
                else applyCrop(list[which - 1].second)
                exitRegion()
            }
            .setNegativeButton("닫기", null)
            .create()
        dlg.show()
        dlg.listView.setOnItemLongClickListener { _, _, pos, _ ->
            if (pos == 0) return@setOnItemLongClickListener true
            val fav = list[pos - 1]
            android.app.AlertDialog.Builder(this)
                .setMessage("'${fav.first}' 삭제할까요?")
                .setPositiveButton("삭제") { _, _ ->
                    list.removeAt(pos - 1); saveFavs(list); dlg.dismiss(); toast("삭제됨")
                }
                .setNegativeButton("취소", null)
                .show()
            true
        }
    }

    private fun exitRegion() {
        b.selectionOverlay.active = false
        b.selectionOverlay.visibility = View.GONE
        b.regionBar.visibility = View.GONE
        b.selectionOverlay.clearSelection()
    }

    /** (재)연결 직후 현재 영역 설정을 호스트에 다시 알려 동기화. */
    private fun sendCropSync() {
        sendInput(InputCodec.crop(curCrop[0], curCrop[1], curCrop[2], curCrop[3]))
    }

    /** 영역을 기기에 저장(앱 종료 후 다시 열어도 유지). */
    private fun saveCrop() {
        prefs.put(Prefs.CROP, "${curCrop[0]},${curCrop[1]},${curCrop[2]},${curCrop[3]}")
    }

    /** 저장된 영역 복원. */
    private fun loadCrop() {
        val parts = prefs.get(Prefs.CROP).split(",")
        if (parts.size == 4) {
            val v = parts.mapNotNull { it.toFloatOrNull() }
            if (v.size == 4 && v[2] > 0f && v[3] > 0f) {
                curCrop[0] = v[0].coerceIn(0f, 1f); curCrop[1] = v[1].coerceIn(0f, 1f)
                curCrop[2] = v[2].coerceIn(0.02f, 1f); curCrop[3] = v[3].coerceIn(0.02f, 1f)
            }
        }
    }

    private fun updateQualityButton() {
        b.txtQualityLabel.text = RtcConfig.QUALITIES[qualityIndex].name
    }

    /** 현재 화질 단계를 B에게 전달 → B가 전송량/프레임레이트 조절 */
    private fun sendQuality() {
        val q = RtcConfig.QUALITIES[qualityIndex]
        sendInput(InputCodec.quality(q.bitrate, q.fps))
    }

    private fun sendInput(json: String) {
        val dc = dataChannel ?: return
        try {
            val buf = ByteBuffer.wrap(json.toByteArray(StandardCharsets.UTF_8))
            dc.send(DataChannel.Buffer(buf, false))
        } catch (e: Exception) { Log.w(TAG, "send: ${e.message}") }
    }

    /** 연결만 끊는다(팩토리/렌더러는 유지). 돌아오면 '바로 접속'으로 재연결. */
    private fun disconnect() {
        AppLog.log("조종", "연결 정리(disconnect)")
        hostScreenOn = null; runOnUiThread { updateHostScreenBadge() }
        mainHandler.removeCallbacks(statsRunnable)
        mainHandler.removeCallbacks(connectTimeout)
        try { remoteTrack?.removeSink(b.renderer) } catch (_: Exception) {}
        remoteTrack = null
        try { signaling?.close() } catch (_: Exception) {}
        signaling = null
        try { dataChannel?.dispose() } catch (_: Exception) {}
        dataChannel = null
        // close() 만 하면 네이티브 자원이 안 풀려 재접속마다 쌓인다 → dispose() 까지.
        try { pc?.close() } catch (_: Exception) {}
        try { pc?.dispose() } catch (_: Exception) {}
        pc = null
        offerSent = false
        connecting = false
    }

    // 백그라운드에서 일정 시간 지나면 연결 정리(데이터 절약). 잠깐 나갔다 오면 유지.
    private val bgDisconnectRunnable = Runnable {
        disconnect()
        reconnectOnResume = true // 다음 복귀 때 재접속 필요
    }

    override fun onStop() {
        AppLog.log("조종", "앱이 백그라운드로 (30초 뒤 연결 정리 예약)")
        // 바로 끊지 않는다 → 잠깐 홈 갔다 오면 연결 유지되어 즉시 보임.
        // 30초 넘게 안 돌아오면 그때 끊어 데이터 절약.
        mainHandler.removeCallbacks(recoveryRunnable)
        mainHandler.removeCallbacks(bgDisconnectRunnable)
        mainHandler.postDelayed(bgDisconnectRunnable, 30_000)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        mainHandler.removeCallbacks(bgDisconnectRunnable) // 복귀했으니 백그라운드 정리 취소
        AppLog.log("조종", "앱 복귀 (연결중=$connecting, ICE=${pc?.iceConnectionState()})")
        val wasActive = prefs.get(Prefs.SESSION_ACTIVE) == "1"
        val hasSaved = prefs.has(Prefs.NET_URL) && prefs.has(Prefs.NET_CODE) && prefs.has(Prefs.NET_PIN)
        if (connecting || factory == null || !hasSaved) return

        val ice = pc?.iceConnectionState()
        val healthy = ice == PeerConnection.IceConnectionState.CONNECTED ||
            ice == PeerConnection.IceConnectionState.COMPLETED
        when {
            pendingAuto -> { pendingAuto = false; reconnectOnResume = false; autoReconnect() }
            healthy && remoteTrack != null -> { /* 연결 유지됨 → 바로 보임, 아무것도 안 함 */ }
            wasActive || reconnectOnResume -> { reconnectOnResume = false; autoReconnect() }
        }
    }

    /** 상태 문구를 txtStatus 와(연결중 화면이면) txtConnecting 양쪽에 표시 */
    private var hostScreenOn: Boolean? = null
    private fun updateHostScreenBadge() {
        val on = hostScreenOn
        b.btnLog.text = when (on) { true -> "로그 · 상대화면 ON"; false -> "로그 · 상대화면 OFF"; null -> "로그" }
        b.btnLog.setTextColor(if (on == false) 0xFFFFB74D.toInt() else 0xFFC7CBD1.toInt())
    }

    private fun setStatus(s: String) {
        AppLog.log("조종", "상태: $s")
        runOnUiThread {
            b.txtStatus.text = s
            if (b.txtConnecting.visibility == View.VISIBLE) b.txtConnecting.text = s
        }
    }

    /** 인증을 보냈는데 8초 안에 offer 가 안 오면(상대 신호 연결이 죽어 있었던 경우 등) 인증을 다시 보낸다(최대 3번). */
    private fun scheduleAuthRetry() {
        mainHandler.postDelayed({
            if (!gotOffer && remoteTrack == null && authTries < 3 && !isFinishing && !isDestroyed && signaling != null) {
                authTries++
                AppLog.log("조종", "offer 가 안 와서 인증 재전송 ($authTries)")
                setStatus("상대 응답 대기… (재시도 $authTries)")
                signaling?.sendAuth(pin, relayMode)
                scheduleAuthRetry()
            }
        }, 8000)
    }

    // 너무 오래 연결 안 되면 입력창으로(무한 "연결 중…" 방지)
    private val connectTimeout = Runnable {
        if (remoteTrack == null && !isFinishing && !isDestroyed) {
            AppLog.log("조종", "30초 넘게 연결 안 됨 → 입력창으로 복귀")
            showForm()
            b.txtStatus.text = "연결이 지연됩니다. 다시 시도하거나 설정을 확인하세요."
        }
    }

    /** 저장값으로 빠르게 재접속(자격증명 캐시 재사용). */
    private fun autoReconnect() {
        val url = prefs.get(Prefs.NET_URL)
        val code = prefs.get(Prefs.NET_CODE)
        pin = prefs.get(Prefs.NET_PIN)
        if (url.isBlank() || code.isBlank() || pin.isBlank()) return
        showConnecting()
        disconnect()
        start(url, code)   // start() 는 cachedIce 가 있으면 재사용 → 빠름
    }

    override fun onDestroy() {
        if (isFinishing) prefs.put(Prefs.SESSION_ACTIVE, "0") // 사용자가 뒤로가기로 나감
        mainHandler.removeCallbacks(recoveryRunnable)
        mainHandler.removeCallbacks(debugRunnable)
        mainHandler.removeCallbacks(bgDisconnectRunnable)
        disconnect()
        try { b.renderer.release() } catch (_: Exception) {}
        try { factory?.dispose() } catch (_: Exception) {}
        factory = null
        try { eglBase.release() } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun toast(m: String) =
        android.widget.Toast.makeText(this, m, android.widget.Toast.LENGTH_SHORT).show()

    companion object {
        private const val TAG = "WebRtcClient"
        const val EXTRA_AUTOCONNECT = "autoconnect"
    }
}
