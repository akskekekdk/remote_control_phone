package com.example.remotectl.webrtc

import com.example.remotectl.host.ControlAccessibilityService
import org.json.JSONObject

/**
 * 데이터 채널로 주고받는 입력 메시지(JSON).
 * 좌표는 0.0~1.0 정규화. 수신 측(B)이 자기 화면 픽셀로 환산한다.
 */
object InputCodec {

    fun tap(x: Float, y: Float) =
        JSONObject().put("t", "tap").put("x", x).put("y", y).toString()

    fun longPress(x: Float, y: Float) =
        JSONObject().put("t", "long").put("x", x).put("y", y).toString()

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durMs: Int) =
        JSONObject().put("t", "swipe")
            .put("x1", x1).put("y1", y1).put("x2", x2).put("y2", y2).put("d", durMs)
            .toString()

    fun key(k: Int) = JSONObject().put("t", "key").put("k", k).toString()

    /** PC 호스트용: 글자 입력(여러 글자 가능). */
    fun text(s: String) = JSONObject().put("t", "text").put("s", s).toString()

    /** PC 호스트용: 특수키(enter/back/tab/esc/space/up/down/left/right 등). */
    fun vkey(k: String) = JSONObject().put("t", "vkey").put("k", k).toString()

    /** 화질(영상 전송량) 변경 요청. bitrate = 초당 비트, fps = 프레임레이트 */
    fun quality(bitrate: Int, fps: Int) =
        JSONObject().put("t", "quality").put("bitrate", bitrate).put("fps", fps).toString()

    /** 화면 영역 선택(크롭). x,y,w,h = 전체 화면 기준 0~1. 전체 보기 = 0,0,1,1 */
    fun crop(x: Float, y: Float, w: Float, h: Float) =
        JSONObject().put("t", "crop").put("x", x).put("y", y).put("w", w).put("h", h).toString()

    /**
     * B 쪽: 수신 메시지를 실제 화면 픽셀 터치로 실행.
     * 크롭 중이면 A가 보는 좌표(선택 영역 기준 0~1)를 전체 화면 좌표로 환산한다.
     */
    fun apply(
        json: String, screenW: Float, screenH: Float,
        cropX: Float = 0f, cropY: Float = 0f, cropW: Float = 1f, cropH: Float = 1f,
    ) {
        val a11y = ControlAccessibilityService.instance ?: return
        val o = JSONObject(json)
        fun px(nx: Double) = (cropX + nx.toFloat() * cropW) * screenW
        fun py(ny: Double) = (cropY + ny.toFloat() * cropH) * screenH
        when (o.getString("t")) {
            "tap" -> a11y.tap(px(o.getDouble("x")), py(o.getDouble("y")))
            "long" -> a11y.longPress(px(o.getDouble("x")), py(o.getDouble("y")))
            "swipe" -> a11y.swipe(
                px(o.getDouble("x1")), py(o.getDouble("y1")),
                px(o.getDouble("x2")), py(o.getDouble("y2")),
                o.getInt("d").toLong()
            )
            "key" -> a11y.globalKey(o.getInt("k"))
        }
    }
}
