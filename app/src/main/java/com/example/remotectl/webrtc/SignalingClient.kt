package com.example.remotectl.webrtc

import android.util.Log
import com.example.remotectl.AppLog
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * WebSocket 신호 클라이언트. 방(room) 코드로 두 폰을 짝지어 주고
 * offer/answer/candidate 를 상대에게 전달한다.
 *
 * 메시지 형식(JSON):
 *   {type:"join", room:"123456", role:"host"|"client"}
 *   {type:"peer-joined"}            // 상대가 들어왔음
 *   {type:"peer-left"}
 *   {type:"offer",  sdp:"..."}
 *   {type:"answer", sdp:"..."}
 *   {type:"candidate", candidate:"...", sdpMid:"...", sdpMLineIndex:0}
 *   {type:"error", message:"..."}
 */
class SignalingClient(
    private val url: String,
    private val room: String,
    private val role: String, // "host" | "client"
    private val listener: Listener,
) {
    interface Listener {
        fun onConnected()
        fun onPeerJoined()
        fun onPeerLeft()
        fun onOffer(sdp: String)
        fun onAnswer(sdp: String)
        fun onCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int)
        fun onAuth(pin: String, relay: Boolean)   // host 쪽: client 가 보낸 PIN + 중계사용 여부
        fun onAuthFail()          // client 쪽: PIN 불일치
        fun onError(message: String)
        fun onClosed()
    }

    private var ws: WebSocket? = null
    private val http = OkHttpClient.Builder()
        // 죽은 연결 감지를 위해 핑은 유지하되 간격을 넉넉히(40s) → LTE 에서 오탐 줄임
        .pingInterval(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile private var active = true
    @Volatile var connectCount = 0   // 진단: 신호 (재)접속 횟수
        private set
    private val scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()

    /** 연결이 끊기면 자동으로 다시 붙는다 (서버가 잠들었다 깨어나도 방으로 복귀). */
    @Volatile var isOpen = false      // 신호 연결이 지금 살아 있는가(호스트 감시용)
        private set
    @Volatile var closedSince = System.currentTimeMillis()   // 마지막으로 연결이 없어진 시각
        private set
    @Volatile private var gen = 0   // 연결마다 올라가는 번호: 교체된(낡은) 연결의 콜백은 무시

    private fun scheduleReconnect(g: Int) {
        if (!active || g != gen) return
        try {
            scheduler.schedule({ if (active && g == gen) connect() }, 3, TimeUnit.SECONDS)
        } catch (_: Exception) {}
    }

    /** 네트워크가 돌아왔거나 절전에서 깨어났을 때: 3초 기다리지 않고 지금 바로 다시 붙는다. */
    fun reconnectNow() {
        if (!active) return
        AppLog.log("신호/$role", "즉시 재접속 요청")
        try { ws?.cancel() } catch (_: Exception) {}
        isOpen = false; closedSince = System.currentTimeMillis()
        connect()
    }

    fun connect() {
        if (!active) return
        connectCount++
        val myGen = ++gen
        AppLog.log("신호/$role", "서버 접속 시도 #$connectCount")
        // 주소 오타(예: wws://) 같은 잘못된 URL 로도 앱이 죽지 않게 처리.
        val req = try {
            Request.Builder().url(url.trim()).build()
        } catch (e: Exception) {
            active = false
            listener.onError("주소가 올바르지 않습니다 (wss:// 로 시작해야 해요)")
            return
        }
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (myGen != gen) { try { webSocket.cancel() } catch (_: Exception) {}; return }
                isOpen = true
                AppLog.log("신호/$role", "서버 연결됨(방 참가)")
                Log.i(TAG, "ws open")
                send(JSONObject().put("type", "join").put("room", room).put("role", role))
                listener.onConnected()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (myGen != gen) return   // 교체된 낡은 연결의 늦은 메시지는 무시(두 스레드가 동시에 처리하는 것 방지)
                try {
                    val o = JSONObject(text)
                    val ty = o.optString("type")
                    if (ty != "candidate") AppLog.log("신호/$role", "수신: $ty")
                    when (ty) {
                        "peer-joined" -> listener.onPeerJoined()
                        "peer-left" -> listener.onPeerLeft()
                        "offer" -> listener.onOffer(o.getString("sdp"))
                        "answer" -> listener.onAnswer(o.getString("sdp"))
                        "candidate" -> listener.onCandidate(
                            o.getString("candidate"),
                            o.optString("sdpMid", null),
                            o.optInt("sdpMLineIndex", 0)
                        )
                        "auth" -> listener.onAuth(o.optString("pin", ""), o.optBoolean("relay", false))
                        "auth-fail" -> listener.onAuthFail()
                        "error" -> listener.onError(o.optString("message", "unknown"))
                    }
                } catch (e: Throwable) {   // 네이티브 오류까지 잡아 읽기 스레드가 죽지 않게
                    Log.w(TAG, "bad msg: ${e.javaClass.simpleName}: ${e.message}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (myGen != gen) return   // 이미 새 연결로 교체됨
                isOpen = false; closedSince = System.currentTimeMillis()
                AppLog.log("신호/$role", "연결 실패: ${t.javaClass.simpleName}: ${t.message} → 3초 후 재접속")
                Log.w(TAG, "ws fail: ${t.message}")
                listener.onError(t.message ?: "연결 실패")
                scheduleReconnect(myGen)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (myGen != gen) return
                isOpen = false; closedSince = System.currentTimeMillis()
                AppLog.log("신호/$role", "연결 닫힘 code=$code reason=$reason")
                listener.onClosed()
                // 4000 = 새 연결로 교체, 4001 = 시도 과다로 잠김 → 자동 재접속하지 않음
                if (code != 4000 && code != 4001) scheduleReconnect(myGen)
            }
        })
    }

    fun sendOffer(sdp: String) =
        send(JSONObject().put("type", "offer").put("sdp", sdp))

    fun sendAnswer(sdp: String) =
        send(JSONObject().put("type", "answer").put("sdp", sdp))

    fun sendAuth(pin: String, relay: Boolean) =
        send(JSONObject().put("type", "auth").put("pin", pin).put("relay", relay))

    fun sendAuthFail() =
        send(JSONObject().put("type", "auth-fail"))

    fun sendCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int) =
        send(
            JSONObject().put("type", "candidate")
                .put("candidate", candidate)
                .put("sdpMid", sdpMid)
                .put("sdpMLineIndex", sdpMLineIndex)
        )

    private fun send(o: JSONObject) {
        val ty = o.optString("type")
        val ok = ws?.send(o.toString()) ?: false
        if (ty != "candidate" || !ok) AppLog.log("신호/$role", "송신: $ty ${if (ok) "OK" else "실패(연결 없음)"}")
    }

    fun close() {
        AppLog.log("신호/$role", "연결 종료(close)")
        active = false
        try { scheduler.shutdownNow() } catch (_: Exception) {}
        try { ws?.close(1000, "bye") } catch (_: Exception) {}
        ws = null
    }

    companion object { private const val TAG = "Signaling" }
}
