# 계량 관리 V8.0 — CAS CI-200 Wi-Fi 전용 Android 앱

PC 없이 **안드로이드 폰에서 바로** CAS CI-200 계근대 인디케이터와
**RS-232 ↔ Wi-Fi 컨버터(TCP 소켓)** 로 통신해 1차·2차·1회 계량을 처리하는 네이티브 Kotlin 앱입니다.
Windows 용 `ci200_weighbridge`(계량 관리 V8.0)와 같은 DB 스키마·계산·화면 구성을 따릅니다.

- 패키지 ID: `kr.jbscale.ci200weighbridge`
- 앱 이름: `계량 관리 V8.0` / 버전 `1.0.2` (versionCode 3)
- 최소 사양: Android 8.0(API 26) 이상, targetSdk 34
- 사용 권한: `INTERNET`, `ACCESS_NETWORK_STATE` (로컬 Wi-Fi TCP 소켓만 사용)

## 1. 폴더 구성

```
android_ci200/
├─ settings.gradle.kts / build.gradle.kts / gradle.properties
└─ app/
   ├─ build.gradle.kts
   └─ src/
      ├─ main/AndroidManifest.xml
      ├─ main/java/kr/jbscale/ci200weighbridge/
      │   ├─ Ci200Protocol.kt      22바이트 CAS 프레임 파서·인코더·스트림 버퍼 (Device ID 0x2C/0x0A 안전)
      │   ├─ Ci200TcpClient.kt     host:port TCP 클라이언트 (NetEye가 Server 모드일 때 · 자동 재연결 2초)
      │   ├─ Ci200TcpServer.kt     TCP 서버 수신 대기 (NetEye S4101WD가 Client 모드일 때 · 기본 포트 4001 · 재접속 교체)
      │   ├─ NetworkUtils.kt        폰의 현재 Wi-Fi IPv4 주소 읽기 (NetEye Target IP 입력용)
      │   ├─ Ci200Simulator.kt     저울 없이 시험하는 내장 시뮬레이터 (0→상승 US→안정 ST→하강)
      │   ├─ WeighMath.kt          실중량·감량(kg/%)·금액 계산 (순수 Kotlin)
      │   ├─ WeightFormat.kt       소수점 자리수 설정(decimal_places) 공통 중량 표시 형식 (화면·증명서·CSV)
      │   ├─ WeighbridgeDb.kt      SQLiteOpenHelper — weighings / vehicles / settings
      │   ├─ SlipPdfGenerator.kt   A4 가로 3연식 계량증명서 PDF + 공유/인쇄
      │   ├─ CsvExporter.kt        완료 내역 CSV(UTF-8 BOM) 공유
      │   ├─ MainActivity.kt       헤더·하단 4탭·CI-200 소스(시뮬레이터/TCP 서버/TCP 클라이언트)·수신 모니터 관리
      │   ├─ WeighFragment.kt      계량 탭 (LED 판·3단 중량판·입력 폼·1차/2차/1회/수동/저장/초기화)
      │   ├─ WaitingFragment.kt    체류 탭 (1차 대기 차량 → 2차 진행/삭제)
      │   ├─ DoneFragment.kt       완료 탭 (검색·CSV 공유·증명서 PDF/인쇄·2차→1차·삭제)
      │   ├─ SettingsFragment.kt   설정 탭 (TCP 서버/클라이언트·내 폰 IP·수신 모니터·옵션·회사정보·차량등록 관리)
      │   ├─ WaitingAdapter.kt / DoneAdapter.kt / VehicleAdapter.kt
      ├─ main/res/                 layout · values · drawable · menu · xml(file_paths) · mipmap(adaptive icon)
      └─ test/java/.../Ci200ParserTest.kt   24개 단위 테스트
```

## 2. 화면 사용법

### 상단 헤더 / 하단 4탭
- 헤더: `계량 관리 V8.0`(노란 글씨) + 연결 pill (`SIM` / `대기 :4001` / `수신됨 (IP)` / `Wi-Fi 연결됨` / `연결 중…` / `연결 실패` / `끊김`)
- 탭: **계량** · **체류** · **완료** · **설정**

### 계량 탭
- 검정 LED 판: 노란 `중량`, 빨간 큰 실시간 중량, 상태 칩(안정/불안정/과부하/연결 끊김), `1차 대기`·`2차 대기`·`1회` 모드 칩, `수동 입력` 배지, SIM/Wi-Fi 배지, 시계.
- 3단 중량판: `1차 중량` · `2차 중량` · `실중량` (수동 모드에서 1·2차 칸 직접 입력 가능)
- 입력 폼: `차량 번호`(분홍, 누르면 저장 차량 목록 드롭다운·선택 시 자동 채움) · `소속 회사`(분홍) · `품 명`(분홍) · `거 래 처`(분홍) · `운전자` · `담당자` · `감량(kg)` · `탑승인원` · `입/출구분`(입고/출고) · `비 고` · (`단가·금액`은 설정에서 켤 때만 표시)
- 버튼: `1차` · `2차` · `1회` · `수동` · `계량 저장`(파란색) · `초기화`

**흐름**
1. `1차` → 차량 정보 입력 → 중량 안정(ST) 후 `계량 저장` → 1차 저장(WAITING) 후 자동으로 `2차 대기`.
2. 중량이 다른 값(출차)으로 바뀌면 `계량 저장` → 실중량 저장(DONE) + 증명서 공유/인쇄 안내.
3. `체류` 탭에서 차량 행을 누르면 2차 모드로 불러와집니다.
4. `1회` → 한 번 잰 중량을 그대로 단발 완료 저장. `수동`을 켜면 중량을 직접 입력합니다(연결 끊김 상태에서도 가능).
5. 같은 차량의 1차 대기 기록이 있을 때 다시 1차 저장하면 "2차 계량으로 전환할까요?" 확인.
6. `불안정(US) 상태에서도 계량 허용`이 켜져 있으면 US 중량도 저장되며 "(불안정 중량으로 저장됨)" 안내가 붙습니다. `OL`(과부하)·연결 끊김은 막힙니다.

### 체류 탭
- 1차만 잰 대기 차량 카드: 차량번호 · 품명 · 거래처 · 1차 중량 · 시각 · 승원. 행 누름/`2차 진행` → 2차 모드, `삭제` → 확인 후 삭제.

### 완료 탭
- 검색(차량번호·거래처·품목) + `엑셀(CSV) 공유`(UTF-8 BOM).
- 항목 누름 → `계량증명서 PDF 공유` / `계량증명서 인쇄` / `2차→1차 복귀` / `삭제`.

### 설정 탭
- **Wi-Fi 컨버터**: `TCP 연결 방식` 라디오 — **TCP 서버(수신 대기, 기본 · 포트 4001)** / **TCP 클라이언트(직접 접속 · `10.11.105.123:5051`)** · `내 폰 IP` 표시(새로고침) · `수신 대기 포트` 또는 NetEye `WAN IP`/`Listen Port` · `시뮬레이터 모드`(신규 설치 기본 ON) · `Wi-Fi 연결`/`연결 해제` 버튼 + 실시간 상태.
- **수신 모니터**: 검정 모노스페이스 콘솔에 연결 이벤트(`서버 시작 :4001`, `클라이언트 접속 IP`, `연결 해제`, `오류: …`)와 마지막 수신 크기·시각, 원시 바이트 ASCII + HEX(최근 25줄)를 표시. `로그 지우기` 버튼.
- 시뮬레이터가 켜져 있을 때 `Wi-Fi 연결`을 누르면 시뮬레이터를 자동으로 끄고(`sim_mode=0` 저장) 곧바로 Wi-Fi(TCP 서버/클라이언트)를 시작합니다.
- **동작 설정**: `불안정(US) 상태에서도 계량 허용`(기본 ON) · `차량번호 클릭 시 저장 목록 자동 표시`(기본 ON) · `단가·금액 표시`(기본 OFF) · `계량 완료 시 증명서 공유/인쇄 묻기`(기본 ON) · **`소수점 자리수`** — `자동(저울 맞춤)`(기본) / `0자리 (1,234)` / `1자리 (1,234.5)` / `2자리 (1,234.56)` / `3자리 (1,234.567)`.
  - 바꾸는 즉시 저장되어 계량 탭으로 돌아가면 바로 적용됩니다(설정 저장 버튼도 함께 저장).
  - `자동(저울 맞춤)`은 최근 수신한 CI-200 프레임의 무게 원문(8바이트)에서 감지한 소수 자리수(예: `-1.62` → 2자리, `12450` → 0자리, `0.24` → 2자리)를 그대로 따라갑니다. 감지값은 `detected_decimals` 설정에 저장됩니다.
  - 적용 범위: 계량 탭 빨간 LED 판·`1차 중량`/`2차 중량`/`실중량` 카드·저장 알림, 체류/완료 목록, 완료 요약(총 실중량), A4 3연식 계량증명서(`총중량`·`공차중량`·`감량`·`실중량`), CSV 중량 열(천 단위 쉼표 없이 고정 자리수), 차량등록 공차중량.
- **회사 정보**: 상호 · TEL · FAX · 주소 · 전표 접두어(기본 `W`) → 계량증명서에 표시.
- **차량등록 관리**: 차량 추가·수정·삭제 (차량번호·소속회사·품명·거래처·운전자·담당자·공차중량·탑승인원·입/출구분·비고).

## 3. Wi-Fi 컨버터 연결 (NetEye S4101WD 포함)

- CI-200 RS-232C 설정은 Windows 용과 동일: `F26=00`, `F27=0`(8N1), `F28=4`(9600bps), `F29=1`, `F30=0`(22바이트 CAS), `F31=1`(연속 전송).
- NetEye S4101WD 실측값: Serial `9600 / 8 / 1 / None / Serial Gateway`, WAN `10.11.105.123`, Client Mode Target `10.11.105.128:4001`, Server Mode Listen Port `5051`.
- **기본(서버 모드)**: 폰이 `0.0.0.0:4001` 에서 수신 대기합니다. 폰 설정 화면의 `내 폰 IP` 를 NetEye S4101WD 의 `Client Mode Target(Server) IP` 에 입력하고 `Target Port` 를 `4001` 로 두면 NetEye 가 접속합니다(`Mode=Client`). 새 연결이 오면 옛 연결을 정리하고 교체하며, 끊기면 다시 대기 상태로 돌아갑니다.
- **클라이언트 모드**: NetEye 를 `Server` 모드(Listen Port 5051)로 바꾼 경우 설정에서 `TCP 클라이언트`를 고릅니다. 기본값 `10.11.105.123:5051` 로 접속하며 끊기면 2초 간격으로 자동 재연결합니다.
- 어느 모드든 CR LF(0x0D 0x0A) 쌍으로만 프레임을 가르고 고정 위치로 해석합니다(Device ID `0x2C`/`0x0A`, Lamp `0xC4` 같은 비-ASCII 바이트 안전). NetEye 가 패킷을 8바이트 + 14바이트로 쪼개 보내도 그대로 이어 붙여 파싱합니다.
- 수신이 안 되면 설정 탭의 `수신 모니터`에서 ASCII/HEX 원시 데이터가 들어오는지 바로 확인할 수 있습니다.

## 4. 계량증명서 (A4 가로 3연식 PDF)

- `android.graphics.pdf.PdfDocument`로 842×595 pt 페이지에 `[공급자]` · `[  보관용  ]` · `[공급받는자]` 3장을 점선 절취선과 함께 그립니다.
- 행: `일자` · `번호` · `차량번호` · `거래처` · `품명` · `총중량` · `공차중량` · `감율/감량` · `실중량` · `계량책임자((인))` · (단가·금액 ON 시 `단가`·`금액`) · `비고` + 꼬리말(증명문구·회사명·주소·TEL/FAX).
- 공유는 `FileProvider` + `ACTION_SEND`, 인쇄는 `PrintManager`(A4 가로)로 처리합니다.

## 5. 계산 규칙

- `기준 = |1차 - 2차|`, `감량(kg)`을 입력하면 그 값을 우선 적용(최대 기준값)하고 감량%를 자동 계산, 아니면 감량% × 기준.
- `실중량 = max(0, 기준 - 감량)` (소수 3자리 반올림).
- `금액 = 실중량을 단가 단위(kg/t)로 환산 × 단가` (단가·금액 표시가 꺼져 있으면 0으로 저장).
- 계량번호: `W-YYYYMMDD-001` (접두어는 설정값).
- 중량 표시: 설정 `decimal_places`(`AUTO` | `0` | `1` | `2` | `3`)에 따라 천 단위 쉼표 + 고정 소수 자리로 표시한다(반올림 HALF_UP). `AUTO`는 저울 프레임에서 감지한 자리수를 따른다. 예) -1.62 → `-2` / `-1.6` / `-1.62` / `-1.620`.

## 6. 빌드 · 테스트

로컬(JDK 17 + Android SDK 34):

```bash
gradle -p android_ci200 testDebugUnitTest assembleDebug
# 결과: android_ci200/app/build/outputs/apk/debug/app-debug.apk
```

GitHub Actions: 저장소 루트의 `build-android.workflow.yml` 을
`.github/workflows/build-android.yml` 로 옮기면 `main` 푸시(`android_ci200/**`)·수동 실행 시
JDK 17 + Android SDK 34 + Gradle 8.7 로 `testDebugUnitTest assembleDebug` 를 돌리고
`CI200_Weighbridge.apk`(debug 서명 → 폰에 바로 설치 가능)를 아티팩트 `CI200_Weighbridge-android-apk` 로 올립니다.

### 단위 테스트 (`Ci200ParserTest.kt`, 24개)
- 22바이트 정상(ST)/불안정(US)/과부하(OL) 프레임, 음수 무게
- 무게 원문 8바이트에서 소수 자리수 감지(`    0.24`→2, `   -1.62`→2, `   12450`→0, `   123.5`→1, OL→0)
- `formatWeight`/`formatPlain` 의 `AUTO`·`0`·`1`·`2`·`3` 자리수·천 단위 쉼표·-0.00 방지·잘못된 설정값 처리
- Device ID `0x2C`(,) · `0x0A`(LF) 프레임, 21바이트 변형(공백 구분자 없음)
- 1바이트씩 조각난 TCP 청크, CR/LF 경계 분할, 쓰레기 앞바이트 재동기화
- 톤(t) 단위 kg 환산, Lamp 비트 해석, 잘못된 헤더 거부
- 실중량·감량(kg/%·0 하한) 계산, kg/t 단가 금액 계산
- 실제 loopback TCP 서버로 `Ci200TcpClient` 접속·조각 수신·파싱
- **실제 NetEye S4101WD + CI-200 캡처 프레임** `53 54 2C 47 53 2C 00 C4 2C 20 20 20 20 30 2E 32 34 20 6B 67 0D 0A` (`ST,GS,\x00\xC4,    0.24 kg`) 통째·8+14바이트 분할 파싱
- `Ci200TcpServer` loopback: 실제 분할 프레임 수신, 연결 해제 후 `listening` 복귀, 재접속, 옛 클라이언트 교체, `stop()` 후 포트 반환
- `NetworkUtils` Wi-Fi IP 선택·오프라인 안전 동작

## 7. 알려진 한계

- 실제 CI-200 장비·Wi-Fi 컨버터·실물 프린터와 실제 휴대폰 화면은 개발 환경(에뮬레이터 없음)에서 확인하지 못했습니다.
  파서·TCP 클라이언트·DB·계산·CSV 는 테스트로 검증했고, 화면/DB 흐름은 Robolectric 스모크 테스트로 확인했습니다.
- `PdfDocument` PDF 생성은 Robolectric 에서는 검증되지 않아(네이티브 미지원), 실기기에서 확인이 필요합니다.
- 80mm 영수증 양식·A4 1매 세로 양식·기간별 보고서는 Android 앱에 포함하지 않았습니다(완료 탭 검색 + CSV + 3연식 PDF 중심).
- Device ID 가 `0x0D`(CR)인 경우 CR LF 프레임 구분이 흔들릴 수 있어 `F26=00`(또는 1~9)을 권장합니다.
