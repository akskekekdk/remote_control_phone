package com.example.remotectl.webrtc

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import com.example.remotectl.AppLog
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import org.webrtc.VideoProcessor
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.charset.StandardCharsets

/**
 * B(피조종) 인터넷 모드. 화면을 WebRTC 영상 트랙으로 송신하고,
 * 데이터 채널로 받은 입력을 접근성 서비스로 주입한다.
 */
class WebRtcHostService : Service() {

    private lateinit var eglBase: EglBase
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var capturer: ScreenCapturerAndroid? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private val cropProcessor = CropProcessor()

    // 현재 크롭 영역(전체 기준 0~1). 입력 좌표 변환에도 쓴다. 전체=(0,0,1,1)
    @Volatile private var cropX = 0f
    @Volatile private var cropY = 0f
    @Volatile private var cropW = 1f
    @Volatile private var cropH = 1f

    /** 캡처된 프레임을 선택 영역만 잘라 인코더로 보낸다(선택 영역만 전송 → 선명·데이터절약). */
    private class CropProcessor : VideoProcessor {
        private var sink: VideoSink? = null
        @Volatile var crop: FloatArray? = null   // x,y,w,h (0~1) / null = 전체
        override fun setSink(s: VideoSink?) { sink = s }
        override fun onCapturerStarted(success: Boolean) {}
        override fun onCapturerStopped() {}
        override fun onFrameCaptured(frame: VideoFrame) {
            val c = crop
            val s = sink ?: return
            if (c == null) { s.onFrame(frame); return }
            try {
                val buf = frame.buffer
                val fw = buf.width; val fh = buf.height
                val cw = (c[2] * fw).toInt().coerceIn(2, fw)
                val ch = (c[3] * fh).toInt().coerceIn(2, fh)
                val cx = (c[0] * fw).toInt().coerceIn(0, fw - cw)
                val cy = (c[1] * fh).toInt().coerceIn(0, fh - ch)
                val outW = cw / 2 * 2; val outH = ch / 2 * 2
                val cropped = buf.cropAndScale(cx, cy, cw, ch, outW, outH)
                val nf = VideoFrame(cropped, frame.rotation, frame.timestampNs)
                s.onFrame(nf)
                nf.release()
            } catch (e: Exception) { s.onFrame(frame) }
        }
    }
    private var helper: SurfaceTextureHelper? = null
    private var signaling: SignalingClient? = null
    private var dataChannel: DataChannel? = null

    private var realW = 0f
    private var realH = 0f
    private var encW = 0
    private var encH = 0

    private var pin = ""
    @Volatile private var authorized = false

    override fun onBind(intent: Intent?): IBinder? = null

    // 화면이 꺼져도(절전) CPU·와이파이가 잠들지 않게 잡아 둔다 → 조종 측 접속이 느려지지 않음
    private var netCb: android.net.ConnectivityManager.NetworkCallback? = null
    private val wdHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var wakeReceiver: android.content.BroadcastReceiver? = null

    // 감시: 신호 연결이 15초 넘게 끊겨 있으면 바로 다시 붙는다(절전/네트워크 전환으로 조용히 죽었을 때).
    private val watchdog = object : Runnable {
        override fun run() {
            try {
                val sc = signaling
                if (sc != null && !sc.isOpen && System.currentTimeMillis() - sc.closedSince > 15_000) {
                    Log.w(TAG, "watchdog: signaling down → reconnect")
                    AppLog.log("호스트", "감시: 신호가 15초 넘게 끊겨 있어 재접속")
                    notifyState("신호 끊김 — 재연결 중…")
                    sc.reconnectNow()
                }
            } catch (_: Exception) {}
            wdHandler.postDelayed(this, 20_000)
        }
    }

    /** 화면이 켜지거나 충전기가 꽂히면(=폰이 깨어남) 바로 신호 연결을 점검·복구한다. */
    private fun registerWakeReceiver() {
        if (wakeReceiver != null) return
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                AppLog.log("호스트", "기기 이벤트: ${i?.action?.substringAfterLast('.')}")
                if (state.isNotEmpty()) notifyState(state)
                sendScreenState()
                val sc = signaling ?: return
                if (!sc.isOpen) sc.reconnectNow()
            }
        }
        val f = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(r, f)
            wakeReceiver = r
        } catch (e: Exception) { Log.w(TAG, "wakeReceiver: ${e.message}") }
    }

    /** 절전·네트워크 전환으로 신호 연결이 조용히 죽었어도, 네트워크가 (다시) 잡히는 즉시 복구한다. */
    private fun watchNetwork() {
        try {
            if (netCb != null) return
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            var first = true
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    if (first) { first = false; return }   // 등록 직후의 첫 호출은 무시
                    Log.i(TAG, "network available → signaling reconnect")
                    AppLog.log("호스트", "네트워크 연결됨 → 신호 즉시 재접속")
                    signaling?.reconnectNow()
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            netCb = cb
        } catch (e: Exception) { Log.w(TAG, "watchNetwork: ${e.message}") }
    }

    private fun unwatchNetwork() {
        try {
            netCb?.let { (getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).unregisterNetworkCallback(it) }
        } catch (_: Exception) {}
        netCb = null
    }

    private var cpuLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    private fun acquireLocks() {
        try {
            if (cpuLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                cpuLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "remotectl:host").apply {
                    setReferenceCounted(false); acquire()
                }
            }
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
                val mode = if (Build.VERSION.SDK_INT >= 29) android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                           else android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wifiLock = wm.createWifiLock(mode, "remotectl:wifi").apply { setReferenceCounted(false); acquire() }
            }
        } catch (e: Exception) { Log.w(TAG, "locks: ${e.message}") }
    }

    private fun releaseLocks() {
        try { cpuLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        cpuLock = null; wifiLock = null
    }

    /** 조종 측이 접속했는데 화면이 꺼져 있으면 깨운다(꺼진 화면은 캡처할 영상이 없어 연결이 늦어짐). */
    private fun wakeScreenIfOff() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (!pm.isInteractive) {
                @Suppress("DEPRECATION")
                pm.newWakeLock(
                    android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        android.os.PowerManager.ON_AFTER_RELEASE,
                    "remotectl:wake").acquire(5000)
            }
        } catch (e: Exception) { Log.w(TAG, "wake: ${e.message}") }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            AppLog.log("호스트", "공유 중지 요청")
            stopEverything()
            try { stopForeground(true) } catch (_: Exception) {}
            stopSelf()
            return START_NOT_STICKY
        }
        AppLog.init(applicationContext)
        AppLog.log("호스트", "서비스 시작 (공유 시작)")
        running = true
        startForeground(NOTIF_ID, buildNotification())
        acquireLocks()
        watchNetwork()
        registerWakeReceiver()
        wdHandler.removeCallbacks(watchdog); wdHandler.postDelayed(watchdog, 20_000)

        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA) ?: run { stopSelf(); return START_NOT_STICKY }
        val room = intent.getStringExtra(EXTRA_ROOM) ?: run { stopSelf(); return START_NOT_STICKY }
        val signalUrl = intent.getStringExtra(EXTRA_URL) ?: RtcConfig.DEFAULT_SIGNALING_URL
        val turnUrl = intent.getStringExtra(EXTRA_TURN_URL)
        val turnUser = intent.getStringExtra(EXTRA_TURN_USER)
        val turnCred = intent.getStringExtra(EXTRA_TURN_CRED)
        val cfKey = intent.getStringExtra(EXTRA_CF_KEY)
        val cfToken = intent.getStringExtra(EXTRA_CF_TOKEN)
        forceRelay = intent.getBooleanExtra(EXTRA_FORCE_RELAY, false)
        pin = intent.getStringExtra(EXTRA_PIN) ?: ""

        computeResolution()
        // ICE 서버는 네트워크(Cloudflare 발급)일 수 있어 백그라운드에서 준비 후 시작
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        Thread({
            // 이 폰이 LTE/5G 면 TURN 을 TCP/TLS 로 (UDP 중계가 모바일에서 끊김)
            val ice = RtcConfig.buildIceServers(cfKey, cfToken, turnUrl, turnUser, turnCred, isCellular())
            // 중계 가능 여부: Cloudflare 발급 성공 또는 직접 TURN 입력
            relayAvailable = (!cfKey.isNullOrBlank() && CloudflareTurn.lastResult.startsWith("OK")) ||
                !turnUrl.isNullOrBlank()
            mainHandler.post {
                try {
                    initWebRtc(data, ice)
                    startSignaling(signalUrl, room)
                } catch (e: Throwable) {
                    // 화면 캡처 권한 만료/재사용 등으로 시작 실패 → 알림만 남은 '멈춘 앱'이 되지 않게 정리
                    Log.e(TAG, "init failed: ${e.javaClass.simpleName}: ${e.message}")
                    AppLog.log("호스트", "초기화 실패: ${e.javaClass.simpleName}: ${e.message}")
                    stopEverything(); stopSelf()
                }
            }
        }, "rc-ice").start()
        return START_STICKY
    }

    /** 이 폰이 셀룰러(LTE/5G)에 있나? → TURN 을 TCP 로 쓰면 중계가 안정적. */
    private fun isCellular(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val nc = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
        } catch (e: Exception) { false }
    }

    private fun computeResolution() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(m)
        realW = m.widthPixels.toFloat()
        realH = m.heightPixels.toFloat()
        val maxDim = 1280
        val scale = minOf(1f, maxDim.toFloat() / maxOf(m.widthPixels, m.heightPixels))
        encW = (m.widthPixels * scale).toInt() / 2 * 2
        encH = (m.heightPixels * scale).toInt() / 2 * 2
        Log.i(TAG, "enc=${encW}x$encH real=${realW}x$realH")
    }

    private var iceServers: List<PeerConnection.IceServer> = emptyList()

    private fun initWebRtc(projectionData: Intent, servers: List<PeerConnection.IceServer>) {
        // 이미 초기화돼 있는데 다시 시작되면(액티비티 재생성/재시작) 옛 자원을 먼저 해제.
        // (안 하면 factory·eglBase·capturer 가 중복 생성돼 누수+이중 캡처로 B 가 무거워짐)
        if (factory != null) stopEverything()
        iceServers = servers
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(applicationContext)
                .createInitializationOptions()
        )
        eglBase = EglBase.create()
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .createPeerConnectionFactory()

        // 화면 캡처 → 영상 트랙 (연결과 무관하게 한 번만 생성, 계속 유지)
        capturer = ScreenCapturerAndroid(projectionData, object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "projection stopped")
                AppLog.log("호스트", "화면 캡처 권한이 시스템에 의해 중지됨 → 공유 종료")
                stopEverything(); try { stopForeground(true) } catch (_: Exception) {}; stopSelf()
            }
        })
        helper = SurfaceTextureHelper.create("CaptureThread", eglBase.eglBaseContext)
        videoSource = factory!!.createVideoSource(true /* isScreencast */)
        videoSource!!.setVideoProcessor(cropProcessor)   // 선택 영역만 잘라 보내기
        capturer!!.initialize(helper, applicationContext, videoSource!!.capturerObserver)
        capturer!!.startCapture(encW, encH, 40)
        videoTrack = factory!!.createVideoTrack("screen0", videoSource)
    }

    @Volatile private var offered = false
    @Volatile private var forceRelay = false
    @Volatile private var relayAvailable = false

    /**
     * 이전 연결 자원을 완전히 해제한다.
     * close() 만 하면 네이티브(ICE 스레드·소켓·메모리)가 안 풀려서,
     * 재접속할 때마다 B 프로세스에 쌓여 시간이 갈수록 B가 느려진다 → dispose() 까지 한다.
     */
    private fun disposePeerConnection() {
        try { dataChannel?.unregisterObserver() } catch (_: Exception) {}
        try { dataChannel?.close() } catch (_: Exception) {}
        try { dataChannel?.dispose() } catch (_: Exception) {}
        dataChannel = null
        videoSender = null
        try { pc?.close() } catch (_: Exception) {}
        try { pc?.dispose() } catch (_: Exception) {}
        pc = null
    }

    /** 접속(재접속)마다 새 PeerConnection 을 만든다 → A가 나갔다 다시 와도 연결됨. */
    private fun createPeerConnection(): Boolean {
        disposePeerConnection()
        offered = false
        val fac = factory ?: run { Log.e(TAG, "createPeerConnection: factory 없음"); return false }

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            // A·B 양쪽 중계(relay/relay)가 모바일에서 가장 안정적. 중계 쓸 수 있을 때만.
            if (forceRelay && relayAvailable)
                iceTransportsType = PeerConnection.IceTransportsType.RELAY
        }
        AppLog.log("호스트", "새 연결 생성 (중계강제=${rtcConfig.iceTransportsType == PeerConnection.IceTransportsType.RELAY})")
        val newPc = fac.createPeerConnection(rtcConfig, object : PcObserver() {
            override fun onIceCandidate(c: IceCandidate) {
                signaling?.sendCandidate(c.sdp, c.sdpMid, c.sdpMLineIndex)
            }
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                AppLog.log("호스트", "ICE 상태: $state")
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED ->
                        notifyState("조종 중 (연결됨)")
                    PeerConnection.IceConnectionState.DISCONNECTED -> notifyState("연결 불안정…")
                    PeerConnection.IceConnectionState.FAILED -> notifyState("연결 실패 — 조종 측 재접속 대기")
                    PeerConnection.IceConnectionState.CLOSED -> notifyState("접속 대기 중")
                    else -> {}
                }
            }
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                AppLog.log("호스트", "ICE 수집: $state")
            }
        }) ?: run { Log.e(TAG, "createPeerConnection 실패"); return false }
        // 재접속마다 영상 트랙을 새로 만들어 붙인다.
        // (닫힌 PeerConnection 에 붙었던 트랙을 재사용하면 새 연결에서 프레임이 안 나감 → 0x0)
        try { videoTrack?.dispose() } catch (_: Exception) {}
        videoTrack = fac.createVideoTrack("screen${System.nanoTime()}", videoSource)
        videoSender = newPc.addTrack(videoTrack, listOf("stream0"))
        applyBitrateCap()
        val dc = newPc.createDataChannel("input", DataChannel.Init())
        dataChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(p: Long) {}
            override fun onStateChange() {
                AppLog.log("호스트", "데이터채널: ${dc.state()}")
                if (dc.state() == DataChannel.State.OPEN) sendScreenState()
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val msg = String(bytes, StandardCharsets.UTF_8)
                try {
                    if (msg.contains("\"quality\"") || msg.contains("\"crop\"")) {
                        val o = org.json.JSONObject(msg)
                        when (o.optString("t")) {
                            "quality" -> {
                                curBitrate = o.optInt("bitrate", curBitrate)
                                curFps = o.optInt("fps", curFps)
                                applyBitrateCap()
                                return
                            }
                            "crop" -> {
                                cropX = o.optDouble("x", 0.0).toFloat()
                                cropY = o.optDouble("y", 0.0).toFloat()
                                cropW = o.optDouble("w", 1.0).toFloat().coerceIn(0.02f, 1f)
                                cropH = o.optDouble("h", 1.0).toFloat().coerceIn(0.02f, 1f)
                                val full = cropX <= 0f && cropY <= 0f && cropW >= 1f && cropH >= 1f
                                cropProcessor.crop = if (full) null else floatArrayOf(cropX, cropY, cropW, cropH)
                                return
                            }
                        }
                    }
                    InputCodec.apply(msg, realW, realH, cropX, cropY, cropW, cropH)
                } catch (e: Exception) { Log.w(TAG, "input apply: ${e.message}") }
            }
        })
        pc = newPc
        return true
    }

    private var videoSender: org.webrtc.RtpSender? = null
    @Volatile private var curBitrate = RtcConfig.QUALITIES[RtcConfig.DEFAULT_QUALITY_INDEX].bitrate
    @Volatile private var curFps = RtcConfig.QUALITIES[RtcConfig.DEFAULT_QUALITY_INDEX].fps

    /** 영상 전송량/프레임레이트 적용. 협상 전에는 encodings 가 비어 있을 수 있어 answer 뒤에도 다시 호출한다. */
    private fun applyBitrateCap() {
        val s = videoSender ?: return
        try {
            val p = s.parameters
            if (p.encodings.isEmpty()) return
            // 혼잡할 때 화질(해상도)을 먼저 낮추고 프레임은 유지 → 반응 부드럽게.
            try { p.degradationPreference = org.webrtc.RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE } catch (_: Exception) {}
            p.encodings.forEach {
                it.maxBitrateBps = curBitrate
                it.maxFramerate = curFps
                // 최소 비트레이트는 두지 않는다.
                // (바닥을 깔면 중계 경로가 혼잡할 때 속도를 못 낮춰 손실 폭증→멈춤이 생김)
                it.minBitrateBps = null
            }
            s.parameters = p
        } catch (e: Exception) {
            Log.w(TAG, "bitrate cap: ${e.message}")
        }
    }

    @Volatile private var lastOfferAt = 0L

    private fun createAndSendOffer() {
        if (offered) return
        val p = pc ?: run { Log.e(TAG, "offer 만들 PeerConnection 없음"); return }
        offered = true
        p.createOffer(object : SdpObserverAdapter() {
            override fun onCreateSuccess(desc: SessionDescription) {
                p.setLocalDescription(SdpObserverAdapter(), desc)
                signaling?.sendOffer(desc.description)
                lastOfferAt = System.currentTimeMillis()
                AppLog.log("호스트", "offer 전송")
            }
            override fun onCreateFailure(error: String?) {
                Log.e(TAG, "createOffer 실패: $error")
                offered = false   // 다음 접속 시도에서 다시 만들 수 있게
            }
        }, MediaConstraints())
    }

    private fun startSignaling(url: String, room: String) {
        signaling = SignalingClient(url, room, "host", object : SignalingClient.Listener {
            override fun onConnected() { Log.i(TAG, "signaling connected (host)"); notifyState("접속 대기 중 (신호 연결됨)") }
            override fun onPeerJoined() {
                // 주의: 여기서 PeerConnection 을 재생성하지 않는다.
                // 신호 WebSocket 이 잠깐 끊겼다 붙어도 peer-joined 가 다시 오는데,
                // 그때마다 재생성하면 멀쩡히 흐르던 영상이 끊긴다(몇초마다 끊김 원인).
                // 영상은 신호와 무관하게 relay 로 계속 흐르므로 기존 연결을 유지한다.
                // 실제 새 연결은 A가 보내는 AUTH 로만 시작한다.
                Log.i(TAG, "client joined (keep existing media)")
            }
            override fun onPeerLeft() { Log.i(TAG, "client left") }
            override fun onError(message: String) { Log.w(TAG, "signaling error: $message") }
            override fun onClosed() { notifyState("신호 끊김 — 재연결 중…") }
            override fun onOffer(sdp: String) {}   // host 가 offer 를 만드는 쪽
            override fun onAuthFail() {}            // host 는 PIN 을 검증하는 쪽

            override fun onAuth(clientPin: String, relay: Boolean) {
                authorized = (clientPin == pin)
                if (!authorized) {
                    Log.w(TAG, "auth failed: wrong PIN")
                    AppLog.log("호스트", "인증 실패(PIN 불일치) — 접속 거부")
                    signaling?.sendAuthFail()
                    return
                }
                // 같은 접속의 인증이 재전송돼(조종 측 재시도) 연달아 오면 협상 중인 연결을 다시 만들지 않는다.
                if (System.currentTimeMillis() - lastOfferAt < 4000 && pc != null) {
                    Log.i(TAG, "duplicate auth ignored"); AppLog.log("호스트", "중복 인증 무시"); return
                }
                AppLog.log("호스트", "인증 성공 → 연결 준비 (중계요청=$relay)")
                wakeScreenIfOff()
                // A가 정한 중계 사용 여부에 맞춘다(같은 망이면 직접, 떨어지면 중계)
                forceRelay = relay
                // 실제 새 핸드셰이크 → 이때만 새 PeerConnection 생성 후 offer
                if (!createPeerConnection()) {
                    Log.w(TAG, "PeerConnection 생성 실패 → 1회 재시도")
                    if (!createPeerConnection()) return
                }
                createAndSendOffer()
                notifyState("접속 중…")
            }

            override fun onAnswer(sdp: String) {
                AppLog.log("호스트", "answer 수신")
                pc?.setRemoteDescription(object : SdpObserverAdapter() {
                    override fun onSetSuccess() { applyBitrateCap() }
                    override fun onSetFailure(error: String?) { AppLog.log("호스트", "answer 적용 실패: $error") }
                }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
            }

            override fun onCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int) {
                pc?.addIceCandidate(IceCandidate(sdpMid, sdpMLineIndex, candidate))
            }
        })
        signaling!!.connect()
    }

    /**
     * 공유 종료. 필드는 즉시 비우고, 시간이 걸리는 네이티브 해제(캡처 정지·연결/팩토리 dispose)는 백그라운드에서 한다.
     * (예전엔 메인 스레드에서 직접 해제해 '공유 중지'를 누르면 앱이 멈추고 중지가 안 되던 문제)
     */
    private fun stopEverything() {
        running = false
        state = ""
        releaseLocks()
        unwatchNetwork()
        wdHandler.removeCallbacks(watchdog)
        try { wakeReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        wakeReceiver = null

        val sig = signaling; val cap = capturer; val dc = dataChannel; val p = pc
        val vt = videoTrack; val vs = videoSource; val h = helper; val f = factory
        val egl = if (::eglBase.isInitialized) eglBase else null
        signaling = null; capturer = null; dataChannel = null; pc = null; videoSender = null
        videoTrack = null; videoSource = null; helper = null; factory = null
        if (sig == null && cap == null && p == null && f == null) return

        Thread({
            AppLog.log("호스트", "자원 해제 시작")
            try { sig?.close() } catch (_: Exception) {}
            try { cap?.stopCapture() } catch (_: Exception) {}
            try { cap?.dispose() } catch (_: Exception) {}
            try { dc?.unregisterObserver() } catch (_: Exception) {}
            try { dc?.close() } catch (_: Exception) {}
            try { dc?.dispose() } catch (_: Exception) {}
            try { p?.close() } catch (_: Exception) {}
            try { p?.dispose() } catch (_: Exception) {}
            try { vt?.dispose() } catch (_: Exception) {}
            try { vs?.dispose() } catch (_: Exception) {}
            try { h?.dispose() } catch (_: Exception) {}
            try { f?.dispose() } catch (_: Exception) {}
            try { egl?.release() } catch (_: Exception) {}
            AppLog.log("호스트", "자원 해제 완료")
        }, "rc-teardown").start()
    }

    override fun onDestroy() { stopEverything(); super.onDestroy() }

    /** 알림 문구로 호스트 상태를 보여 준다(멈춘 건지 대기 중인지 구분). */
    private fun screenOn(): Boolean =
        try { (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive } catch (_: Exception) { true }

    /** 조종 측에 이 폰의 화면 켜짐/꺼짐을 알린다(데이터채널이 열려 있을 때). */
    private fun sendScreenState() {
        val d = dataChannel ?: return
        try {
            if (d.state() != DataChannel.State.OPEN) return
            val m = """{"t":"screen","on":${screenOn()}}"""
            d.send(DataChannel.Buffer(java.nio.ByteBuffer.wrap(m.toByteArray(StandardCharsets.UTF_8)), false))
        } catch (_: Exception) {}
    }

    private fun notifyState(text0: String) {
        val text = text0.substringBefore(" · ") + " · 화면 " + (if (screenOn()) "켜짐" else "꺼짐")
        state = text
        AppLog.log("호스트", "상태: $text")
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (_: Exception) {}
    }

    private fun buildNotification(text: String = "이 폰의 화면이 원격으로 공유되고 있습니다"): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "원격 화면 공유(인터넷)", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("화면 공유 중 (인터넷)")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(true)
            .build()
    }

    companion object {
        @Volatile var running = false          // 공유 서비스가 실행 중인가(화면 표시·중지 버튼 동기화)
        @Volatile var state = ""               // 화면/알림에 보일 현재 상태 문구
        private const val TAG = "WebRtcHost"
        private const val CHANNEL = "rc_webrtc"
        private const val NOTIF_ID = 43
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_ROOM = "room"
        const val EXTRA_URL = "url"
        const val EXTRA_TURN_URL = "turn_url"
        const val EXTRA_TURN_USER = "turn_user"
        const val EXTRA_TURN_CRED = "turn_cred"
        const val EXTRA_CF_KEY = "cf_key"
        const val EXTRA_CF_TOKEN = "cf_token"
        const val EXTRA_FORCE_RELAY = "force_relay"
        const val EXTRA_PIN = "pin"
        const val ACTION_STOP = "stop"
    }
}
