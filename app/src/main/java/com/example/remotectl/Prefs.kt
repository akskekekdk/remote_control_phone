package com.example.remotectl

import android.content.Context

/** 지난 연결값 저장 (즐겨찾기처럼 다음에 바로 쓰기). */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("remotectl", Context.MODE_PRIVATE)

    fun get(key: String, def: String = ""): String = sp.getString(key, def) ?: def
    fun put(key: String, value: String) { sp.edit().putString(key, value).apply() }
    fun has(key: String): Boolean = !sp.getString(key, null).isNullOrBlank()

    companion object {
        // 마지막으로 조종(A)한 연결 방식: "wifi" | "internet"
        const val LAST_MODE = "last_mode"
        // 와이파이 모드
        const val WIFI_IP = "wifi_ip"
        const val WIFI_PIN = "wifi_pin"
        // 인터넷 모드
        const val NET_URL = "net_url"
        const val NET_CODE = "net_code"
        const val NET_PIN = "net_pin"
        const val NET_TURN_URL = "net_turn_url"
        const val NET_TURN_USER = "net_turn_user"
        const val NET_TURN_CRED = "net_turn_cred"
        // Cloudflare TURN (자동 자격증명 발급)
        const val CF_KEY_ID = "cf_key_id"
        const val CF_TOKEN = "cf_token"
        // 이번 달 중계(TURN) 수신량
        const val USAGE_MONTH = "usage_month"
        const val USAGE_BYTES = "usage_bytes"
        // 화질 단계 index
        const val QUALITY_INDEX = "quality_index"
        // 영역 선택(크롭) "x,y,w,h" (전체 화면 기준 0~1). 없으면 전체.
        const val CROP = "crop"
        // 핀치 줌 상태 "zoom,transX,transY". 앱을 껐다 켜도 유지.
        const val ZOOM = "zoom"
        // 연결 안정 우선: 직접연결 대신 TURN 중계 강제 ("1"=켜짐)
        const val FORCE_RELAY = "force_relay"
        // 조종 세션 진행 중 표시("1") — 앱이 백그라운드에서 종료돼도 복귀 시 자동 재접속
        const val SESSION_ACTIVE = "session_active"
        // 업데이트 완료 안내용: 마지막으로 실행한 versionCode, 설치 예정 버전의 변경 내용
        const val LAST_VERSION_CODE = "last_version_code"
        const val PENDING_UPDATE_CODE = "pending_update_code"
        const val PENDING_UPDATE_NOTES = "pending_update_notes"
    }
}
