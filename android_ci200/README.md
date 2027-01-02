# CI-600 모니터 — CAS CI-600A / CI-200 Wi-Fi 원격 중량 모니터 (Android)

폰에서 **외부에서도** CAS CI-600(CI-200A 호환) 인디케이터의 중량을 확인하는 원격 모니터 앱입니다.
RS-232 ↔ Wi-Fi/LTE 컨버터(NetEye S4101WD 등, TCP 소켓)를 통해 22바이트 CAS 프레임을 받아 큰 숫자로 보여 주고,
영점(ZERO)과 1·2차 접점(SP1·SP2) 설정값을 원격으로 보낼 수 있습니다.

**v2.0.0 개편**: 차량 계근(체류·완료·차량등록·증명서·CSV)과 중량 그래프를 화면에서 걷어내고,
"현재 중량 + 영점 + 접점 설정"만 남긴 깔끔한 원격 모니터로 바꿨습니다. 보낸 명령이 저울에 적용됐는지
저울의 **명령 메아리(echo)로 확인**해 주는 `저울 적용 확인` 표시가 새로 들어갔습니다.

- 패키지 ID: `kr.jbscale.ci200weighbridge` (v1.0.8과 동일 → 덮어 설치 시 저장된 연결·설정 유지)
- 앱 이름: `CI-600 모니터` / 버전 `2.0.0` (versionCode 10)
- 서명: 기존과 같은 debug 서명 키 (SHA-256 `7f23c4a8f983c93a4f5a0c668f9f3f0189d9af6507fcada4821367ba44472f8a`)
- 최소 사양: Android 8.0(API 26) 이상, targetSdk 34
- 사용 권한: `INTERNET`, `ACCESS_NETWORK_STATE` (TCP 소켓만 사용)

## 1. 폴더 구성

```
android_ci200/
├─ settings.gradle.kts / build.gradle.kts / gradle.properties
└─ app/
   ├─ build.gradle.kts
   └─ src/
      ├─ main/AndroidManifest.xml
      ├─ main/java/kr/jbscale/ci200weighbridge/
      │   ├─ Ci200Protocol.kt      22바이트 CAS 프레임 파서·인코더·스트림 버퍼 (Device ID 0x2C/0x0A 안전) + 원격 영점 `D{dd}KZ` · 중량 요청 `D{dd}KW` · 접점 설정 `D{dd}S{step}{5자리}` (Menu-2207=6)
      │   ├─ CommandAck.kt         v2.0.0: 저울 명령 메아리 해석(CommandEchoParser — 공백·CR/LF·대소문자 정규화) + 대기/일치/시간초과 추적(CommandAckTracker, 1.8초)
      │   ├─ Ci200TcpClient.kt     host:port TCP 클라이언트 (NetEye가 Server 모드일 때 · 자동 재연결 2초 · send() · onCommandEcho 콜백)
      │   ├─ Ci200TcpServer.kt     TCP 서버 수신 대기 (NetEye S4101WD가 Client 모드일 때 · 기본 포트 4001 · 재접속 교체 · send() · onCommandEcho 콜백)
      │   ├─ NetworkUtils.kt        폰의 현재 Wi-Fi IPv4 주소 읽기 (NetEye Target IP 입력용)
      │   ├─ Ci200Simulator.kt     저울 없이 시험하는 내장 시뮬레이터 (0→상승 US→안정 ST→하강 · zero() 영점)
      │   ├─ WeighMath.kt          실중량·감량 계산 (순수 Kotlin, DB 호환용)
      │   ├─ WeightFormat.kt       소수점 자리수 설정(decimal_places) 공통 중량 표시 형식 (화면·저장값)
      │   ├─ WeighbridgeDb.kt      SQLiteOpenHelper — settings / weighings / vehicles / graph_samples (v1.x 스키마 그대로 유지)
      │   ├─ MainActivity.kt       흰 상단 앱 바 + 연결 배지 · 하단 2탭(모니터/설정) · CI-200 소스(시뮬레이터/TCP 서버/TCP 클라이언트) · F31=4 중량 자동 요청 폴링 · 영점/접점 명령 송신 · 명령 메아리 ACK 대기/확인 · 수신 모니터
      │   ├─ MonitorFragment.kt    v2.0.0 모니터 탭 — 다크 히어로 중량 카드 · 영점(ZERO) · 접점 설정(SP1/SP2) · 빠른 연결 배너 · 저울 적용 확인 캡션
      │   ├─ SettingsFragment.kt   v2.0.0 설정 탭 — 원격 연결 · 저울 설정 · 통신 모니터(접기/펼치기)
      │   └─ WeightGraphModel.kt   v1.0.7~1.0.8 그래프 순수 Kotlin 모델 (화면에서는 제거, 단위 테스트로만 유지)
      ├─ main/res/                 layout(activity_main · fragment_monitor · fragment_settings) · values · drawable · color · menu · mipmap
      └─ test/java/.../            Ci200ParserTest.kt(43) · CommandAckTest.kt(13) · WeightGraphModelTest.kt(19) · GraphIntervalTest.kt(24) = 99개
```

## 2. 화면 사용법

### 상단 앱 바 / 하단 2탭
- 흰 앱 바: 제목 **`CI-600 모니터`** + 연결 배지 — `● 연결됨`(초록) / `● 연결 중`(호박) / `● 연결 안 됨`(회색, 오류 시 빨강) / `● 시뮬레이터`(호박)
- 하단 탭: **모니터** · **설정**

### 모니터 탭 (한 화면에 들어오는 깔끔한 구성)
- **현재 중량 카드** (다크 슬레이트 `#111827`, 둥근 20dp)
  - 위 줄: `현재 중량` · 상태 pill(`안정` 초록 / `불안정` 호박 / `과부하`·`오류` 빨강 / `대기`·`연결 중` 회색) · 마지막 수신 시각 `HH:mm:ss`
  - 가운데: **초대형 중량 숫자**(최대 64sp, 모노스페이스, 길면 자동 축소) + `kg`. 안정이면 흰색, 불안정이면 호박색(`#FBBF24`), 과부하·오류면 빨간색(`#F87171`). 마이너스 중량(`-22`)과 `decimal_places`(자동/0~3) 소수 규칙 그대로.
  - 아래: 지금 연결 원본 한 줄 — TCP 클라이언트 모드면 `14.5.175.83:45051` 같은 대상 주소(+ 연결 상태), 서버 모드면 `수신됨 (IP) · :4001` / `NetEye 접속 대기 · 포트 4001`, 시뮬레이터면 `내장 시뮬레이터`.
  - **`영점 (ZERO)`** 버튼(노란색, 52dp 높이) — 누르면 `D{dd}KZ` 전송, 아래 캡션에 적용 확인을 표시.
- **접점 설정 카드** (흰 카드, 둥근 16dp, 1dp 테두리)
  - 머리: `접점 설정` + `ID 00` pill(설정의 Device ID 반영)
  - `SP1`(1차) · `SP2`(2차): 숫자 입력칸 + 파란 `전송` 버튼. 입력값은 `sp1_value` / `sp2_value` 에 저장.
  - 전송 결과는 각 줄 아래 캡션에만 표시하고, 화면에 `D00S100200 / D00S200350 (Menu-2207=6)` 같은 원시 프로토콜 문자열은 띄우지 않습니다(프로토콜 안내는 설정 탭에 있음).
  - 숫자가 아니거나 0~99999 범위를 벗어나면 빨간 캡션(`숫자를 입력해 주세요` / `0 ~ 99999 범위로 입력해 주세요`).
- **빠른 연결 배너** — 연결이 안 됐을 때만(`연결 중`/`접속 대기`/`끊김`/`실패`) 카드 위에 나타나는 슬림 배너: `다시 연결`(즉시 재시도) · `연결 설정`(설정 탭으로 이동).
- **없는 것**: 중량 그래프, `기록 주기`·`보기 구간`, `1차/2차/실중량` 3단 중량판, 차량 입력 폼, 계근 버튼.

### 명령 적용 확인 (저울 메아리 ACK, v2.0.0)
CAS CI-600A 매뉴얼 Appendix 2(Command Mode 2, `Menu-2207 = 6`)는 `D{ID}S1{5자리}` · `D{ID}S2{5자리}` · `D{ID}KZ` 명령에 대해
**"Return the received"** — 즉 저울이 명령을 받아 적용하면 **보낸 명령을 그대로 되돌려 보냅니다**. 앱은 이 메아리를 잡아 적용 여부를 확인합니다.

- `SP1 전송` / `SP2 전송` / `영점 (ZERO)` 을 누르면: `전송 중…` → **`확인 중…`**(호박, 최대 1.8초)
- 저울이 **정확히 같은 명령**을 되돌려 보내면: **`✓ 저울 적용 확인 (200) · 13:58:12 확인`**(초록) + 짧은 진동. 영점은 **`✓ 영점 적용 확인 · 13:58:12`**.
- 1.8초 안에 메아리가 없으면: **`⚠ 응답 없음 (연결·Menu-2207=6 확인)`** — 확인되지 않은 것을 확인됐다고 하지 않습니다.
- **시뮬레이터 모드**에서는 약 120ms 뒤 같은 메아리를 돌려준 것으로 처리해 `… (시뮬레이터)` 표시와 함께 확인 동작을 그대로 시험할 수 있습니다.
- 다른 값(예: `D00S100201`) · 다른 접점(`S2`) · 다른 Device ID(`D01…`) · 다른 종류(`KZ`)의 메아리는 확인으로 치지 않습니다.
- 맞은 메아리는 `설정 → 통신 모니터` 에 `[ACK 확인] D00S100200 — SP1 200 적용 확인` 처럼 남습니다(원시 `RX`/`TX` 바이트 줄도 그대로 있음).
- 중량 요청 `D{dd}KW` 메아리는 확인 대상이 아니므로 조용히 무시합니다.

### 설정 탭
- **원격 연결 (Wi-Fi / LTE)** 카드: `TCP 서버`(폰이 수신 대기·기본) / `TCP 클라이언트`(폰이 NetEye `IP:포트` 로 직접 접속) · `내 폰 IP`(새로고침) · `수신 대기 포트` 또는 `NetEye IP`/`포트` · `시뮬레이터 모드` · `연결`/`연결 해제` 버튼과 상태 문구.
- **저울 설정** 카드: `저울 Device ID (F26, 00~99)` · `소수점 자리수`(자동/0~3, 바꾸는 즉시 저장) · `F31=4 명령 모드 (중량 자동 요청)` 스위치 · Command Mode 2 안내(`COM1: Menu-2207 = 6 / COM2: Menu-2212 = 6`, `200 → D00S100200`).
- **통신 모니터** 카드: `접기`/`펼치기` 토글 · `로그 지우기` · 마지막 수신 요약 · 검정 모노스페이스 콘솔(ASCII + HEX 원시 줄, 연결 이벤트, `TX`/`RX`, `[ACK 확인]`).
- 맨 아래 `설정 저장` 버튼 — 연결 설정·시뮬레이터·명령 모드·소수 자리수·Device ID 를 저장하고 소스를 다시 시작합니다.
- v1.x 의 계근용 항목(`불안정 계량 허용`, `단가·금액 표시`, `차량번호 자동 목록`, `회사 정보`, `차량등록 관리`)은 화면에서 제거했습니다. DB 테이블과 설정 키(`allow_unstable`, `show_price`, `company_*` 등)는 그대로 남아 있어 기존 설치가 그대로 올라갑니다.

## 3. Wi-Fi/LTE 컨버터 연결 (NetEye S4101WD 포함)

- CI-200/CI-600 RS-232C 설정: `F26=00`(Device ID), `F27=0`(8N1), `F28=4`(9600bps), `F29=1`(PC·보조표시기), `F30=0`(22바이트 CAS), `F31=1`(연속 전송) 또는 `F31=4`(명령 모드).
  - `F31=1`(연속 전송): 저울이 22바이트 프레임을 계속 보내므로 앱의 `F31=4 명령 모드` 스위치는 끕니다.
  - `F31=4`(명령 모드): 저울은 명령을 받을 때만 응답합니다. 앱이 `poll_interval_ms`(기본 300ms)마다 `D{dd}KW\r\n` 을 보내 실시간 중량을 받고, `영점` 의 `D{dd}KZ\r\n`·접점 `전송` 의 `D{dd}S…\r\n` 도 함께 동작합니다.
- NetEye S4101WD 실측값: Serial `9600 / 8 / 1 / None / Serial Gateway`, WAN `10.11.105.123`, Client Mode Target `10.11.105.128:4001`, Server Mode Listen Port `5051`.
- **기본(서버 모드)**: 폰이 `0.0.0.0:4001` 에서 수신 대기합니다. `내 폰 IP` 를 NetEye 의 `Client Mode Target(Server) IP`, `Target Port` 를 `4001` 로 두면 NetEye 가 접속합니다.
- **클라이언트 모드**: NetEye 를 `Server` 모드로 둔 경우 `TCP 클라이언트`를 고르고 NetEye WAN `IP:포트`(예: `14.5.175.83:45051`)를 넣습니다. 끊기면 2초 간격으로 자동 재연결합니다.
- 어느 모드든 CR LF(0x0D 0x0A) 쌍으로만 프레임을 가르고 고정 위치로 해석합니다(Device ID `0x2C`/`0x0A`, Lamp `0xC4` 같은 비-ASCII 바이트 안전).
- **마이너스 공백 무게**: CI-600A 매뉴얼 9-4 의 `-135kg` 예시는 `" -  135 "` 처럼 부호와 숫자 사이에 공백이 있습니다. `Ci200Protocol.normalizeWeightNumber()` 가 `"-135"` 로 읽습니다.
- **단위 자리([17:20]) 와 릴레이 상태 바이트**: 표준 CAS 22바이트(`Menu-2206=1`)는 `[17]`=공백, `[18:20]`=단위(`kg`, ` g`, ` t`)입니다. CI-600A `Menu-2206=4` 의 릴레이 상태 바이트가 `[17]` 에 있어도 단위는 `[18:20]` 그대로 읽습니다.
- **원격 영점(ZERO)**: `D` + `dd`(F26 두 자리) + `KZ` + CR LF. 예) `D00KZ\r\n` = `44 30 30 4B 5A 0D 0A`.
- **원격 중량 요청**: `D` + `dd` + `KW` + CR LF. 예) `D00KW\r\n` = `44 30 30 4B 57 0D 0A`.
- **접점 설정(S1/S2)**: `D` + `dd` + `S` + `step`(1~6) + `00000`(5자리, 소수점 없이 정수) + CR LF. 예) `D00S100200\r\n`(1차 200), `D00S200350\r\n`(2차 350). 입력값은 현재 표시 소수 자리수만큼 10^dp 를 곱한 정수로 보냅니다(매뉴얼 "Please input without the decimal point.").
- **명령 메아리(ACK)**: CI-600A 는 위 세 명령을 받아 적용하면 보낸 명령을 그대로 되돌려 보냅니다(`Return the received`). `Ci200FrameBuffer` 는 이 메아리를 프레임 오류로 세지 않고 `onCommandEcho` 로 넘기고, `MainActivity` 가 `CommandAckTracker` 로 보낸 명령과 **정확히 같은지** 비교해 모니터 화면에 `저울 적용 확인` / `응답 없음` 을 표시합니다.

## 4. 빌드 · 테스트

로컬(JDK 17 + Android SDK 34 + Gradle 8.7):

```bash
gradle -p android_ci200 testDebugUnitTest lintDebug assembleDebug
# 결과: android_ci200/app/build/outputs/apk/debug/app-debug.apk
```

### 단위 테스트 99개 (`Ci200ParserTest` 43 + `CommandAckTest` 13 + `WeightGraphModelTest` 19 + `GraphIntervalTest` 24)
- 22바이트 정상(ST)/불안정(US)/과부하(OL) 프레임, 음수 무게(`" -  135 "` → `-135`), Device ID `0x2C`/`0x0A`, 21바이트 변형, 릴레이 상태 바이트, 톤(t)·그램(g) 단위 kg 환산, Lamp 비트 해석
- 무게 원문 8바이트 소수 자리수 감지와 `formatWeight`/`formatPlain` (AUTO·0~3, 천 단위 쉼표, -0.00 방지)
- 1바이트씩 조각난 TCP 청크, CR/LF 경계 분할, 쓰레기 앞바이트 재동기화
- **실제 NetEye S4101WD + CI-200 캡처 프레임** `53 54 2C 47 53 2C 00 C4 2C 20 20 20 20 30 2E 32 34 20 6B 67 0D 0A` 파싱
- `Ci200TcpServer`/`Ci200TcpClient` loopback: 수신·재접속·연결 교체·`send()` 전달, `D00KZ`·`D00KW`·`D00S…` 왕복
- `Ci200FrameBuffer` 명령 메아리: `D00KW`/`D00KZ`/`D00S101500`/`D00S203000` 메아리를 오류 0으로 건너뛰기, step 이 1~6 밖인 `D00S701500` 은 오류로 세기
- **v2.0.0 `CommandAckTest`**: `D00S100200`·`D00S200350`·`D00KZ`·`D00KW` 해석, 공백·CR/LF·소문자 정규화(`"  d00s100200 \r\n"` → `D00S100200`), 깨진 형식 거부(`D00S701500`·`D00S10020`·`D00KX` 등),
  같은 명령만 일치(다른 값·다른 접점·다른 ID·다른 종류는 불일치), 한 번 확인된 대기 항목 재사용 금지, 같은 명령 연속 전송 시 최신 항목 우선, 1.8초 시간 초과 후 늦은 메아리 거부,
  `Ci200FrameBuffer` 가 메아리를 콜백으로 한 번씩 넘기고 프레임은 그대로 파싱하는지 확인
- 그래프 순수 모델(`WeightGraphModelTest` 19 · `GraphIntervalTest` 24): v1.0.7~1.0.8 로직 회귀 방지용으로 유지 (화면에서는 제거)

## 5. 알려진 한계

- 실제 CI-600/CI-200 인디케이터·컨버터·실제 폰 화면은 개발 환경(에뮬레이터 없음)에서 확인하지 못했습니다. 파서·TCP·ACK 추적은 단위/loopback 테스트와 `lintDebug` 오류 0·`assembleDebug` 성공으로 검증했습니다.
- 명령 적용 확인(메아리)은 CAS CI-600A 매뉴얼 Appendix 2 의 `Return the received` 를 근거로 구현했습니다. 실제 저울이 보내는 메아리의 지연·형태는 실기기에서 한 번 확인해 주세요(1.8초 안에 에코가 오지 않으면 `응답 없음`으로 표시됩니다).
- `F31=4 명령 모드` 스위치는 기본 ON 입니다. 저울을 연속 송신(`F31=1`)으로 두면 설정에서 스위치를 끄세요.
- Device ID 가 `0x0D`(CR)이면 CR LF 프레임 구분이 흔들릴 수 있어 `F26=00`(또는 1~9)을 권장합니다.
- v1.x 의 계근용 기능(체류·완료 탭, 차량등록, A4 계량증명서 PDF, CSV, 그래프 화면)은 이 버전에서 제거했습니다. DB(`weighings`·`vehicles`·`graph_samples`)와 설정 키는 그대로 남아 있습니다.
- `D{ID}HT\r\n`(접점 값 읽기) 응답은 포맷 필드 폭이 모호해 해석하지 않습니다. 접점 확인은 `D{ID}S…` 명령의 정확한 메아리로만 판단합니다.
