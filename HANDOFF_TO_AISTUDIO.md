# 인수인계 — 초당예반 태블릿주문 (Google AI Studio / 다른 AI 도구로 넘길 때)

브랜치: `feature/tablet-menu` · 저장소: `taekchonee/ChodangApps` · 작성 2026-12-03

> 먼저 `REPORT_FOR_OWNER.md` 맨 위의 ⚠ (저장소 비공개 → 릴리스 404) 를 읽을 것. 이 문제가 풀리기 전에는 매장 기기가 업데이트·원격 설정을 못 받는다.

---

## 1. 구조 한눈에

```
[태블릿: com.chodang.tablet "초당메뉴판"]  WebView 껍데기
     │  http://<포스기IP>:8080/tablet   (자동 탐색: /api/tablet/wait 응답에 "bowls" 포함)
     ▼
[포스기: com.chodang.servemark "서빙 표시"]  접근성 서비스 + HTTP 서버(8080)
     ├─ KdsServer.kt   ─ /tablet, /tablet-assets/*, /api/tablet/*
     ├─ TabletHub.kt   ─ 슬롯·주문 대기열·품절·메모·설정·대기시간 학습 (SharedPreferences + JSONL 로그)
     ├─ VoiceOrderRunner.kt ─ 이지포스(com.kicc.easypos.tablet) 자동 터치 (태블릿 주문은 enqueueTagged)
     └─ RemoteConfig.kt ─ GitHub 릴리스 led-sign-latest 에서 tablet.html / tablet-menu.json 받아 씀 (없으면 APK 내장본)
[직원 폰: staff.html "태블릿" 탭(사장님 모드)]  → /api/tablet/admin*
[직원 앱 사장님 모드: 예약문자 자동답장]  staff 앱 안 (reserve/ReserveReply.kt), 고른 SIM(eSIM)으로 온 문자에만 같은 SIM 으로 답장
```

중앙 DB 는 따로 없음. 포스기 서빙 표시 앱이 곧 서버(매장 LAN 전용).

## 2. 파일 지도

| 파일 | 내용 | 바꿀 일이 생기면 |
|---|---|---|
| `config/tablet.html` | 태블릿 웹앱 전체 (바닐라 JS 한 파일, 외부 라이브러리 없음, QR 인코더 내장) | 화면·문구·흐름 |
| `config/tablet-menu.json` | 메뉴·가격·카테고리·세트 구성·POS 버튼 이름(`pos`/`posSolo`)·문구(`texts`)·Q&A·업셀·요청 프리셋 | **메뉴 바꿀 땐 이것만** |
| `config/tablet-assets/` | 메뉴 사진 `<id>.jpg`(500×500), `maesil.gif` — servemark APK 에 내장 | 사진 교체 |
| `config/staff.html` | 직원 앱 화면. `sec-tablet` / `tabTabletBtn` 이 태블릿 관리 탭 | 관리 기능 |
| `android/servemark/.../TabletHub.kt` | 서버 로직 (아래 3절 규칙) | 규칙 변경 시 신중히 |
| `android/servemark/.../KdsServer.kt` | 라우팅 (`handleTablet`) | API 추가 |
| `android/servemark/.../VoiceOrderRunner.kt` | 포스 자동 입력. `enqueueTagged`, `isBusy`, `UNSURE_PREFIX` | ⚠ 매장 핵심, 건드리면 실기 시험 필수 |
| `android/servemark/.../ServeService.kt` | 📝 메모 오버레이, TabletHub 생성 | |
| `android/tablet/` | 태블릿 껍데기 앱 (MainActivity: 포스 탐색, 화면 꺼짐→`chodangReset()`, 켜짐→`chodangWake()`, 뒤로가기 차단, 화면 고정) | |
| `android/staff/.../reserve/ReserveReply.kt` | 예약 문자 자동답장 (ReserveRules 판단 규칙 + ReserveSmsReceiver), 화면은 staff.html `rvCard` | 사장님 모드 전용, 기본 꺼짐 |
| `.github/workflows/build-apk.yml` | main 푸시 때만 빌드 → 릴리스 업로드 | |

## 3. 꼭 지켜야 할 규칙 (바꾸면 사고 남)

1. **같은 orderId 는 한 번만 접수** — 태블릿은 재전송 때 같은 orderId 를 씀. 서버는 `synchronized` 안에서 확인+등록을 한 번에.
2. **포스 자동 입력은 한 번에 1건**, 순서는 슬롯 번호 → 접수 시각.
3. **실패 주문은 절대 자동 재입력하지 않음** → FAILED + 주방/직원 알림. 재시작 시 PROCESSING 이던 주문도 FAILED.
4. **"주문" 버튼까지 눌렀는데 창이 안 닫힘** = `UNSURE:` 실패 → 알림 문구가 "수동 입력"이 아니라 "들어갔는지 확인".
5. 메뉴 버튼이 하나라도 안 보이면 아무것도 누르지 않고 창을 닫음 (VoiceOrderRunner 기존 규칙).
6. 자동답장: 기본 OFF / 키워드 포함 / 휴대폰 국번만 / 영문 발신자 제외 / 번호당 하루 1회 / 하루 60건 / 링크 비면 안 보냄.

## 4. API (포스기 :8080, 본문은 text/plain JSON)

| 메서드 · 경로 | 용도 |
|---|---|
| GET `/tablet` | 태블릿 웹앱 |
| GET `/tablet-assets/<파일>` | 사진 (파일명 정규식 검사, 폴더 밖 접근 차단) |
| GET `/api/tablet/menu` | tablet-menu.json + 품절 반영 |
| GET `/api/tablet/boot?device=` | 슬롯 상태·설정·대기 정보·주간 순위 |
| POST `/api/tablet/claim?slot=&device=` | 호수 점유 |
| POST `/api/tablet/heartbeat?slot=&device=` | 살아 있음 (`ok:false` = 해제됨) |
| POST `/api/tablet/order` | 주문 `{orderId, slot, device, table, partySize, posItems[{name,qty}], lines, requests, total, myBowls}` → `PENDING` / 오류 `code: SLOT·SOLDOUT` |
| GET `/api/tablet/order?id=` | 상태 `PENDING·PROCESSING·COMPLETED·FAILED` + 대기 그릇·예상 분 |
| GET `/api/tablet/wait` | 현재 대기 그릇 수 (태블릿 앱의 포스 탐색용) |
| GET `/api/tablet/admin` | 관리 화면 자료 |
| POST `/api/tablet/admin/soldout?name=&on=1\|0` | 품절 |
| POST `/api/tablet/admin/release?slot=` | 호수 강제 해제 |
| POST `/api/tablet/admin/settings` | 설정 저장 (허용된 키만: reservePhone, naverUrl, delayNoticeMin 등) |
| GET `/api/state` 의 `tabletAlerts` | 주방 화면 알림 |

## 5. 에셋 교체

- 사진: `config/tablet-assets/<메뉴id>.jpg`. id 목록은 `tablet-menu.json` 의 `items[].id`:
  - set1 set2 chodang jjamppong hanwoo jeonbok hwangtae kongguksu yeolmu jeyuk sondubu soju beer makgeolli moju cider cola zerocola rice
- GIF: `config/tablet-assets/maesil.gif`
- 사진은 servemark APK 안에 들어가므로 **사진을 바꾸면 main 푸시 → 자동 빌드 → 포스기 앱 업데이트** 가 필요함.
- 메뉴·가격·문구·Q&A 는 `tablet-menu.json` 만 고치고 main 에 푸시하면 됨. 포스기가 릴리스에서 받아 쓰므로 앱 재설치는 필요 없음.
- POS 버튼 이름이 틀리면 `items[].pos` (2인 세트 구성) / `posSolo` 를 이지포스 화면 글자와 **완전히 같게** 고칠 것. 옵션 팝업이 뜨는 메뉴는 `부모>옵션` 형식(예: `모주>모주(병)`). 실제 포스 확인(2026-12-03): 콩국수, 음료수(콜라·사이다·제로콜라 공통), 모주 → 옵션 창 모주(잔)/모주(병).

## 6. 빌드 · 배포

**자동 (정식)** — main 에 푸시하면 GitHub Actions 가 실행됨 (작업 브랜치는 빌드 안 함):
```
git checkout main
git merge feature/tablet-menu     # 사장님 승인 후
git push origin main
```
릴리스 `led-sign-latest` 에 다음이 올라감: `serve-mark.apk`, `tablet-menu.apk`, `kitchen.apk`, `staff-alert.apk`, `led-sign.apk`, `version.json`, `settings.json`, `kds.html`, `tablet.html`, `tablet-menu.json`.

**로컬 빌드** (JDK 17 + Android SDK):
```
cd android
gradle assembleDebug          # 또는 :tablet:assembleDebug 처럼 모듈 하나만
```
- 서명: `android/keystore/shared-debug.jks` (모든 앱 공용) → 같은 키라서 업데이트 설치가 가능함.
- 버전 코드: `100 + (그 앱 폴더의 git 커밋 수)`. git 기록이 없는 복사본에서 빌드하면 번호가 낮게 나와서 덮어 설치가 안 됨.

**웹앱만 PC 에서 미리 보기**: 실제 포스가 없어도 됨. 가짜 서버를 띄워 `config/` 를 서빙하고 `/api/tablet/*` 에 응답하면 됨. 이번 작업 때 쓴 가짜 서버는 임시 폴더에 있었으므로, 필요하면 위 4절 API 표대로 다시 만들 것.

## 7. 시험 방법 (가상 휴대폰)

- 서빙 표시 앱 설치 → 접근성 켜기:
  `adb shell settings put secure enabled_accessibility_services com.chodang.servemark/com.chodang.servemark.ServeService`
- 포트 연결 `adb forward tcp:18080 tcp:8080` 후, 4절 API 를 순서대로 호출 (점유 → 주문 → 상태 → 중복 → 품절 → 관리).
- 이지포스가 없으면 주문은 PROCESSING 에서 멈춤. `POST /api/voice_order/cancel` 로 비우면 FAILED 경로까지 시험할 수 있음.
- 문자: `adb emu sms send 01012345678 "예약 문의"` (가상 문자라 실제로 발송되지 않음).

## 8. 아직 남은 일

- 실제 이지포스에서 태블릿 주문 1~2건 실기 시험
- 포스 버튼 이름 3개 확인, 사진·GIF, 예약 정보 입력, Q&A 초안 검토
- 태블릿 화면 위 검은 띠(디스플레이 컷아웃) — 실제 태블릿에서 보고 `layoutInDisplayCutoutMode` 조정
- 대기 화면 QR 을 실제 휴대폰으로 찍어 확인
- (선택) 15초 지연 방송을 직원 폰 전체 대신 일부에게만
- (기존 코드, 이번에 손 안 댐) `VoiceOrderRunner.statusJson()` 이 메인 스레드가 아닌 곳에서 대기열을 읽음 → 드물게 오류가 날 수 있음
