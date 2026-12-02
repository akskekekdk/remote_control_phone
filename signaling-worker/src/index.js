/**
 * 원격조종 신호(signaling) 서버 — Cloudflare Workers + Durable Objects 버전.
 *
 * Render(signaling.js)와 똑같은 역할: 방 코드로 두 폰/PC(host=피조종, client=조종)를
 * 짝지어 offer/answer/candidate 를 중계. 영상·입력은 WebRTC P2P 로 흐르며 여기를 안 거침.
 *
 * 장점: 무료 플랜에서도 항상 켜져 있어(안 잠듦) 첫 연결이 빠르고 안정적.
 *
 * 메시지 형식은 Render 버전과 동일하므로 앱/PC 호스트 코드는 신호서버 주소만 바꾸면 된다.
 */

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === "/" || url.pathname === "/health") {
      return new Response("signaling ok", { headers: { "content-type": "text/plain" } });
    }
    if (url.pathname === "/ws") {
      if (request.headers.get("Upgrade") !== "websocket") {
        return new Response("expected websocket", { status: 426 });
      }
      // 모든 방을 하나의 Durable Object 가 관리(트래픽이 작아 충분).
      const id = env.SIGNALING.idFromName("global");
      const stub = env.SIGNALING.get(id);
      return stub.fetch(request);
    }
    return new Response("not found", { status: 404 });
  },
};

// --- 무차별 대입 차단 설정 ---
const FAIL_THRESHOLD = 5;
const LOCK_MS = 5 * 60 * 1000;

export class Signaling {
  constructor(state, env) {
    this.state = state;
    // 실패 카운터(메모리). 공격 중엔 DO 가 깨어 있어 유지되고, 한가해지면 초기화돼도 무방.
    this.roomFails = new Map();
    this.ipFails = new Map();
  }

  // WebSocket 업그레이드 → hibernation 방식으로 수락(한가할 때 비용 안 나감)
  async fetch(request) {
    const pair = new WebSocketPair();
    const client = pair[0];
    const server = pair[1];
    const ip = request.headers.get("cf-connecting-ip") || "";
    this.state.acceptWebSocket(server);
    server.serializeAttachment({ room: null, role: null, ip });
    return new Response(null, { status: 101, webSocket: client });
  }

  rolesInRoom(room, selfWs, selfRole) {
    const roles = new Set();
    for (const w of this.state.getWebSockets()) {
      const a = w === selfWs ? { room, role: selfRole } : w.deserializeAttachment();
      if (a && a.room === room && a.role) roles.add(a.role);
    }
    return roles;
  }

  socketsInRoom(room, role) {
    const out = [];
    for (const w of this.state.getWebSockets()) {
      const a = w.deserializeAttachment();
      if (a && a.room === room && (!role || a.role === role)) out.push(w);
    }
    return out;
  }

  async webSocketMessage(ws, raw) {
    let msg;
    try { msg = JSON.parse(typeof raw === "string" ? raw : new TextDecoder().decode(raw)); }
    catch { return; }
    const att = ws.deserializeAttachment() || {};

    if (msg.type === "join") {
      const room = String(msg.room || "").trim();
      const role = msg.role === "host" ? "host" : "client";
      if (!room) { this.send(ws, { type: "error", message: "room 없음" }); return; }

      // 조종(client) 접속만 잠금 검사 (피조종은 계속 재접속해야 하므로 제외)
      if (role === "client" && (this.isLocked(this.roomFails, room) || this.isLocked(this.ipFails, att.ip))) {
        const sec = Math.max(this.lockRemaining(this.roomFails, room), this.lockRemaining(this.ipFails, att.ip));
        this.send(ws, { type: "error", message: `시도가 너무 많습니다. ${sec}초 후 다시 시도하세요.` });
        try { ws.close(4001, "locked"); } catch {}
        return;
      }

      // 같은 역할이 이미 있으면 '최신 연결 우선' — 옛 연결을 끊고 교체
      for (const other of this.socketsInRoom(room, role)) {
        if (other !== ws) { try { other.close(4000, "replaced by new connection"); } catch {} }
      }
      ws.serializeAttachment({ room, role, ip: att.ip });

      const roles = this.rolesInRoom(room, ws, role);
      if (roles.has("host") && roles.has("client")) {
        for (const w of this.socketsInRoom(room, null)) this.send(w, { type: "peer-joined" });
      }
      return;
    }

    if (["offer", "answer", "candidate", "auth", "auth-fail"].includes(msg.type)) {
      const room = att.room;
      if (!room) return;
      const peerRole = att.role === "host" ? "client" : "host";
      const targets = this.socketsInRoom(room, peerRole);

      if (msg.type === "auth-fail" && att.role === "host") {
        this.addFail(this.roomFails, room);
        for (const t of targets) { const a = t.deserializeAttachment(); if (a) this.addFail(this.ipFails, a.ip); }
      }
      if (msg.type === "offer" && att.role === "host") {
        this.clearFail(this.roomFails, room);
        for (const t of targets) { const a = t.deserializeAttachment(); if (a) this.clearFail(this.ipFails, a.ip); }
      }
      for (const t of targets) this.send(t, msg);
    }
  }

  async webSocketClose(ws) {
    const att = ws.deserializeAttachment();
    if (!att || !att.room) return;
    const peerRole = att.role === "host" ? "client" : "host";
    for (const w of this.socketsInRoom(att.room, peerRole)) this.send(w, { type: "peer-left" });
  }

  async webSocketError(ws) { /* 닫힘 처리에 맡김 */ }

  send(ws, obj) { try { ws.send(JSON.stringify(obj)); } catch {} }
  isLocked(map, key) { const e = map.get(key); return !!(e && e.lockedUntil && Date.now() < e.lockedUntil); }
  lockRemaining(map, key) { const e = map.get(key); if (!e || !e.lockedUntil) return 0; return Math.max(0, Math.ceil((e.lockedUntil - Date.now()) / 1000)); }
  addFail(map, key) { if (!key) return; const e = map.get(key) || { count: 0, lockedUntil: 0 }; e.count += 1; if (e.count >= FAIL_THRESHOLD) { e.lockedUntil = Date.now() + LOCK_MS; e.count = 0; } map.set(key, e); }
  clearFail(map, key) { if (key) map.delete(key); }
}
