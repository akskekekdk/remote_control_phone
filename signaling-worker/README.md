# 신호 서버 — Cloudflare Workers (무료, 안 잠듦)

Render 대신 Cloudflare 무료 플랜으로 신호 서버를 올린다. 항상 켜져 있어 첫 연결이 빠르고
"주소 못 찾음" 같은 문제가 없다. 영상·입력은 원래도 안 거치므로 속도(렉)에는 영향 없음.

## 올리는 법 (한 번)

PC(또는 아무 컴퓨터)에서, **Node.js** 가 깔려 있어야 한다(https://nodejs.org, LTS).

```bash
cd signaling-worker
npm install          # wrangler 설치
npx wrangler login   # 브라우저가 열리면 Cloudflare 로그인/허용
npx wrangler deploy  # 배포
```

- 처음 배포하면 **workers.dev 하위 도메인**을 한 번 정하라고 할 수 있다(예: myname).
- 배포가 끝나면 주소가 나온다:
  `https://rc-signaling.<하위도메인>.workers.dev`
- 신호 서버 주소(앱·config 에 넣을 값)는 뒤에 `/ws` 를 붙인다:
  **`wss://rc-signaling.<하위도메인>.workers.dev/ws`**

> 참고: Durable Objects 는 무료 플랜에서도 쓸 수 있다(SQLite 기반). 신호용은 트래픽이 아주 작아
> 무료 한도로 충분하다. 만약 결제 안내가 뜨면, 계정에서 Workers 를 한 번 활성화하면 된다.

## 적용

1. 위에서 얻은 `wss://rc-signaling.<하위도메인>.workers.dev/ws` 를
   - 폰 앱의 **"신호 서버 주소"** 칸,
   - PC `config.ini` 의 **url**
   에 넣는다(피조종·조종 양쪽 같게).
2. 기존 Render 주소는 더 이상 필요 없다(지워도 됨).

## 확인

브라우저로 `https://rc-signaling.<하위도메인>.workers.dev/health` 를 열어
`signaling ok` 가 나오면 정상.

## 로컬 테스트(선택)

```bash
npx wrangler dev
```
로 로컬에서 띄울 수 있다.
