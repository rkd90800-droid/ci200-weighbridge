# -*- coding: utf-8 -*-
"""PySide6 UI 공통 스타일시트 — CAS 계량관리 v8.0 방식(1차/2차/수동 → 계량) 배치.

화면 배치
---------
- 좌측 상단: 「1차계량 완료(체류)」 목록 + 체류 N건 배지
- 좌측 중단: 차량정보 입력 폼 — 분홍색 필수 칸(차량번호·품명·거래처)
             (+ show_price=ON 일 때만 단가·금액)
- 좌측 하단: 1차(공차)중량 / 2차(영차)중량 / 실중량 박스 + 버튼
             [1차(F5)] [2차(F6)] [수동] [계량(F8)] / [전표 출력] [PDF] [초기화]
- 우측 상단: 현황 3단(체류차량 수·금일 계량수·금일 계량 총량) + LED 램프 + 초대형 LED 중량판
- 우측 하단: 「계량완료내역」 표 (수정·전표 재발행·삭제·기간조회·엑셀)
단가·금액 스타일은 show_price 가 켜졌을 때만 보인다(pricePanel).
"""

STYLE = """
QMainWindow, QWidget {
    background: #eef1f6;
    color: #16233a;
    font-family: 'Malgun Gothic', '맑은 고딕', 'Noto Sans KR', 'Segoe UI', sans-serif;
    font-size: 9.5pt;
}
/* ---------------- 상단 메뉴 줄 + 타이틀 배너 ---------------- */
QFrame#headerBar { background: #12233f; border: none; }
QFrame#menuBar { background: #1a2e52; border: none; }
QTabBar#mainTabs { background: transparent; }
QTabBar#mainTabs::tab {
    background: transparent;
    color: #b9cbe8;
    padding: 5px 18px;
    margin: 0;
    border: none;
    border-bottom: 2px solid transparent;
    font-weight: 700;
    font-size: 10pt;
}
QTabBar#mainTabs::tab:selected {
    background: transparent;
    color: #ffffff;
    border-bottom: 2px solid #4ea1ff;
}
QTabBar#mainTabs::tab:hover:!selected { background: #22395f; color: #ffffff; }
QFrame#titleBanner { background: #16294a; border: none; }
QLabel#appTitle {
    color: #ffffff;
    font-size: 14pt;
    font-weight: 800;
    background: transparent;
    padding: 3px 4px 3px 2px;
    letter-spacing: 0.5px;
}
QLabel#titleSub {
    color: #8fa9cf;
    background: transparent;
    font-size: 9pt;
    font-weight: 700;
}
/* ---------------- 통신/장비 바 ---------------- */
QFrame#commBar {
    background: #f7f9fc;
    border: 1px solid #c6d0e0;
    border-left: none;
    border-right: none;
}
#commBar QLabel { background: transparent; }
/* ---------------- 공통 입력/버튼 ---------------- */
QGroupBox {
    background: #ffffff;
    border: 1px solid #d5dce8;
    border-radius: 6px;
    margin-top: 12px;
    padding: 10px 8px 8px 8px;
    font-weight: 700;
    color: #1f3864;
}
QGroupBox::title {
    subcontrol-origin: margin;
    left: 12px;
    padding: 0 5px;
}
QLineEdit, QComboBox, QDateEdit, QSpinBox, QDoubleSpinBox, QPlainTextEdit {
    background: #ffffff;
    border: 1px solid #c3ccd9;
    border-radius: 3px;
    padding: 2px 6px;
    min-height: 19px;
    selection-background-color: #1e4f9e;
}
QLineEdit:focus, QComboBox:focus, QDateEdit:focus, QPlainTextEdit:focus {
    border: 2px solid #2f5aa8;
}
QLineEdit[readOnly="true"] { background: #f4f7fc; color: #2c3a52; }
QPushButton {
    background: #ffffff;
    border: 1px solid #b9c3d3;
    border-radius: 4px;
    padding: 4px 8px;
    font-weight: 700;
    min-height: 18px;
}
QPushButton:hover { background: #e9effa; border-color: #2f5aa8; }
QPushButton:pressed { background: #d7e2f4; }
QPushButton:disabled { color: #9aa3b0; background: #eef0f3; border-color: #d6dbe3; }
QPushButton:checked {
    background: #2f5aa8; color: white; border-color: #1f3864;
}
QPushButton#primaryBtn {
    background: #1f6f43; color: white; border: 1px solid #185a36;
    font-size: 11pt; font-weight: 800; padding: 8px 14px;
}
QPushButton#primaryBtn:hover { background: #23804e; }
QPushButton#primaryBtn:disabled { background: #a8bcb0; border-color: #a8bcb0; color: #eef3ef; }

/* ---------------- 좌측 상단 「1차계량 완료(체류)」 ---------------- */
QFrame#waitingPanel {
    background: #ffffff;
    border: 1px solid #9fb0cc;
    border-radius: 4px;
}
QFrame#waitingHeader {
    background: #1f3864;
    border: none;
    border-top-left-radius: 3px;
    border-top-right-radius: 3px;
}
QLabel#waitingHeaderTitle {
    color: #ffffff;
    background: transparent;
    font-size: 11pt;
    font-weight: 800;
    letter-spacing: 1px;
    padding: 2px 0;
}
QLabel#countBadge {
    background: #ffd166;
    color: #3a2a00;
    border-radius: 9px;
    padding: 1px 10px;
    font-weight: 800;
    font-size: 9pt;
}
QFrame#waitingHeader QPushButton#compactBtn {
    background: #2c4a7e;
    color: #ffffff;
    border: 1px solid #4a6ea8;
    border-radius: 3px;
    padding: 2px 8px;
    font-size: 8.6pt;
    min-height: 14px;
}
QFrame#waitingHeader QPushButton#compactBtn:hover { background: #3a5f9c; }

/* ---------------- 좌측 「차량정보」 패널 ---------------- */
QFrame#vehiclePanel {
    background: #ffffff;
    border: 1px solid #9fb0cc;
    border-radius: 4px;
}
QFrame#panelHeader {
    background: #1f3864;
    border: none;
    border-top-left-radius: 3px;
    border-top-right-radius: 3px;
}
QLabel#panelHeaderTitle {
    color: #ffffff;
    background: transparent;
    font-size: 12pt;
    font-weight: 800;
    letter-spacing: 2px;
    padding: 2px 0;
}
QLabel#modeBadge {
    border-radius: 10px;
    padding: 2px 12px;
    font-weight: 800;
    font-size: 9.5pt;
    color: #ffffff;
    background: #4b6a9a;
}
QLabel#modeBadge[mode="first"] { background: #1f9a55; }
QLabel#modeBadge[mode="second"] { background: #2f6fd0; }
QLabel#modeBadge[mode="manual"] { background: #d07a00; }
QPushButton#manualBtn {
    background: #eef4ff;
    color: #1f3864;
    border: 1px solid #9fb8de;
    border-radius: 4px;
    font-weight: 800;
    font-size: 10pt;
    padding: 5px 6px;
    min-height: 20px;
}
QPushButton#manualBtn:hover { background: #dbe7fb; border-color: #2f5aa8; }
QPushButton#manualBtn:checked {
    background: #e07b00; color: #ffffff; border: 1px solid #a85c00;
}
QLabel#formLabel {
    background: #dfe9f7;
    border: 1px solid #b9c9e2;
    border-radius: 3px;
    color: #1b3a66;
    font-weight: 800;
    padding: 2px 4px;
    font-size: 8.6pt;
}
QLabel#reqLabel {
    background: #ffd3de;
    border: 1px solid #e58aa4;
    border-radius: 3px;
    color: #8a1438;
    font-weight: 800;
    padding: 2px 4px;
    font-size: 8.6pt;
}
QLineEdit#formEdit, QDateEdit#formEdit {
    border: 1px solid #b9c6da;
    border-radius: 3px;
    padding: 2px 6px;
    min-height: 19px;
    background: #ffffff;
}
QLineEdit#reqEdit {
    background: #ffe0e6;
    border: 1px solid #e58aa4;
    border-radius: 3px;
    padding: 2px 6px;
    min-height: 19px;
    color: #3d1020;
    font-weight: 700;
}
QLineEdit#reqEdit:focus { border: 2px solid #d6336c; background: #ffd0da; }
QLineEdit#reqEdit[required="true"] { background: #ffe0e6; }
QLineEdit#vehicleEdit {
    background: #ffe0e6;
    border: 1px solid #e58aa4;
    border-radius: 3px;
    padding: 1px 6px;
    min-height: 26px;
    font-size: 14pt;
    font-weight: 800;
    color: #5b1027;
}
QLineEdit#vehicleEdit:focus { border: 2px solid #d6336c; }
QLineEdit#lossPctEdit {
    border: 1px solid #b9c6da;
    border-radius: 3px;
    padding: 2px 4px;
    min-height: 19px;
    background: #ffffff;
    color: #10233f;
    font-size: 10.5pt;
    font-weight: 800;
    font-family: 'Consolas', 'DejaVu Sans Mono', monospace;
}
QLabel#lossWeightLabel {
    background: #f1f5fb;
    border: 1px solid #c0cbdc;
    border-radius: 3px;
    color: #1f3864;
    font-weight: 800;
    font-family: 'Consolas', 'DejaVu Sans Mono', monospace;
    padding: 2px 6px;
}
/* ---------------- 단가·금액 (show_price=ON 일 때만 보임) ---------------- */
QFrame#pricePanel {
    background: #fff8e6;
    border: 1px solid #e6cf94;
    border-radius: 3px;
}
QFrame#pricePanel QLabel { background: transparent; font-weight: 800; color: #6b4a00; }
QLineEdit#priceEdit {
    border: 1px solid #d8bd7a;
    border-radius: 3px;
    padding: 2px 6px;
    min-height: 19px;
    background: #ffffff;
    color: #10233f;
    font-weight: 800;
    font-family: 'Consolas', 'DejaVu Sans Mono', monospace;
}
QLabel#amountLabel {
    background: #ffffff;
    border: 1px solid #d8bd7a;
    border-radius: 3px;
    padding: 2px 8px;
    color: #8a2b00;
    font-weight: 800;
    font-family: 'Consolas', 'DejaVu Sans Mono', monospace;
}
/* ---------------- 3단 계량 표시 박스 (가로 3칸) ---------------- */
QFrame#measureBox {
    background: #ffffff;
    border: 1px solid #9fb0cc;
    border-radius: 3px;
}
QLabel#measureTitle {
    background: #e8eef8;
    color: #1f3864;
    font-weight: 800;
    font-size: 8.6pt;
    padding: 2px 6px;
    border-bottom: 1px solid #c9d5e8;
}
QLineEdit#timeSmall {
    background: transparent;
    border: none;
    color: #5a6b86;
    font-family: 'Consolas', 'DejaVu Sans Mono', monospace;
    font-size: 8.6pt;
    font-weight: 700;
    padding: 0 2px;
    min-height: 14px;
}
QFrame#weightLight { background: #eef3fb; border: none; }
QFrame#weightDark { background: #334155; border: none; }
QFrame#weightNet { background: #e7e4ff; border: none; }
QLineEdit#weightEdit {
    background: transparent;
    border: none;
    color: #10233f;
    font-size: 16pt;
    font-weight: 800;
    font-family: 'Consolas', 'DejaVu Sans Mono', monospace;
    padding: 1px 6px;
    min-height: 26px;
}
QFrame#weightDark QLineEdit#weightEdit { color: #ffffff; }
QLabel#unitLabel {
    color: #44506a;
    font-weight: 800;
    background: transparent;
    padding-right: 6px;
}
QFrame#weightDark QLabel#unitLabel { color: #e2e8f0; }
QLineEdit#weightEdit[manual="true"] {
    background: #fff1cc;
    color: #7a3f00;
}
QFrame#weightDark QLineEdit#weightEdit[manual="true"] {
    background: #6b4a00;
    color: #fff4e0;
}
QLabel#netBox {
    background: transparent;
    color: #1f2f7a;
    border: none;
    font-family: 'Consolas', 'DejaVu Sans Mono', monospace;
    font-size: 16pt;
    font-weight: 800;
    padding: 1px 4px;
}
QLabel#selLabel {
    background: #eef4ff;
    border: 1px solid #c5d4ee;
    border-radius: 4px;
    padding: 2px 7px;
    color: #1f3864;
    font-weight: 700;
    font-size: 8.4pt;
}
/* ---------------- 동작 버튼 ---------------- */
QPushButton#firstBtn {
    background: #1f7a45; color: #ffffff; border: 2px solid #17603a;
    font-size: 10pt; font-weight: 800; padding: 5px 4px; min-height: 22px;
}
QPushButton#firstBtn:hover { background: #24894f; }
QPushButton#firstBtn[active="true"] { border: 2px solid #ffb300; }
QPushButton#secondBtn {
    background: #1f3864; color: #ffffff; border: 2px solid #16294a;
    font-size: 10pt; font-weight: 800; padding: 5px 4px; min-height: 22px;
}
QPushButton#secondBtn:hover { background: #2a4a82; }
QPushButton#secondBtn[active="true"] { border: 2px solid #ffb300; }
QPushButton#manualBtn[active="true"] { border: 2px solid #ffb300; }
QPushButton#measureBtn {
    background: #0f6b3a; color: #ffffff; border: 2px solid #0a4a28;
    font-size: 12pt; font-weight: 800; padding: 5px 4px; min-height: 22px;
}
QPushButton#measureBtn:hover { background: #14854a; }
QPushButton#printBtn {
    background: #ffffff; color: #1f3864; border: 1px solid #1f3864;
    font-weight: 800; padding: 4px 4px;
}
QPushButton#printBtn:hover { background: #e9effa; }
QPushButton#pdfBtn { font-weight: 800; color: #1f3864; }
QPushButton#clearBtn { font-weight: 800; color: #44506a; }
/* ---------------- 우상단 현황 3단 박스 ---------------- */
QFrame#statusColumn {
    background: #ffffff;
    border: 1px solid #9fb0cc;
    border-radius: 4px;
}
QFrame#statBoxLight { background: #f3f6fb; border: 1px solid #cdd8e8; border-radius: 3px; }
QFrame#statBoxPink { background: #fff1f6; border: 1px solid #f3c3d5; border-radius: 3px; }
QFrame#statBoxAccent { background: #f0ecff; border: 1px solid #b9aef2; border-radius: 3px; }
QLabel#statKey {
    background: transparent;
    color: #1f3864;
    font-weight: 800;
    font-size: 8.6pt;
}
QLabel#statValueLight {
    background: #ffffff;
    color: #10233f;
    border: 1px solid #c3d0e4;
    border-radius: 3px;
    font-size: 12pt;
    font-weight: 800;
    padding: 1px 5px;
}
QLabel#statValuePink {
    background: #ffffff;
    color: #c21d63;
    border: 1px solid #f0b5cb;
    border-radius: 3px;
    font-size: 12pt;
    font-weight: 800;
    padding: 1px 5px;
}
QLabel#statValueAccent {
    background: #ffffff;
    color: #3a2a9c;
    border: 1px solid #b9aef2;
    border-radius: 3px;
    font-size: 11.5pt;
    font-weight: 800;
    padding: 1px 5px;
}
/* ---------------- 통신/상태 LED 램프 박스 ---------------- */
QFrame#lampPanel {
    background: #0f1b2d;
    border: 1px solid #22375a;
    border-radius: 4px;
}
QLabel#lampTag {
    background: transparent;
    color: #8fa9cf;
    font-family: 'Consolas', 'DejaVu Sans Mono', monospace;
    font-size: 9pt;
    font-weight: 800;
}
QLabel#lampCount {
    background: transparent;
    color: #56708f;
    font-family: 'Consolas', 'DejaVu Sans Mono', monospace;
    font-size: 9pt;
    font-weight: 800;
}
QLabel#lampCount[active="true"] { color: #35ff7a; }
QLabel#lampState {
    background: transparent;
    color: #8fa4c0;
    font-weight: 800;
    font-size: 9pt;
}
QLabel#lampState[state="on"] { color: #35ff7a; }
QLabel#lampCaption {
    background: transparent;
    color: #a9bbd4;
    font-size: 8pt;
    font-weight: 700;
}
/* ---------------- 초대형 LED 중량판 ---------------- */
QFrame#weightBanner {
    background: #0b1a33;
    border: 1px solid #16345f;
    border-radius: 4px;
}
QFrame#ledPanel {
    background: #05090f;
    border: 2px solid #1f3b2c;
    border-radius: 4px;
}
QLabel#weightDisplay {
    background: transparent;
    color: #35ff7a;
    border: none;
    font-family: 'Consolas', 'DejaVu Sans Mono', 'Courier New', monospace;
    font-size: 46pt;
    font-weight: 800;
    padding: 0 4px 0 10px;
}
QLabel#weightUnit {
    background: transparent;
    color: #b8ffd4;
    border: none;
    font-family: 'Consolas', 'DejaVu Sans Mono', monospace;
    font-size: 19pt;
    font-weight: 800;
    padding: 0 10px 0 2px;
}
/* ---------------- 체류차량 / 계량완료내역 공통 ---------------- */
QLabel#vSectionTitle {
    background: #1f3864;
    color: #ffffff;
    font-weight: 800;
    font-size: 10pt;
    padding: 6px 3px;
    border-radius: 2px;
}
QFrame#donePanel {
    background: #ffffff;
    border: 1px solid #9fb0cc;
    border-radius: 4px;
}
QFrame#doneHeader {
    background: #1f3864;
    border: none;
    border-top-left-radius: 3px;
    border-top-right-radius: 3px;
}
QLabel#doneHeaderTitle {
    color: #ffffff;
    background: transparent;
    font-size: 11pt;
    font-weight: 800;
    letter-spacing: 1px;
    padding: 2px 0;
}
QFrame#doneHeader QLabel { background: transparent; color: #dbe6f7; font-weight: 700; font-size: 8.8pt; }
QFrame#doneHeader QPushButton {
    background: #2c4a7e; color: #ffffff; border: 1px solid #4a6ea8;
    border-radius: 3px; padding: 2px 8px; font-size: 8.6pt; min-height: 14px;
}
QFrame#doneHeader QPushButton:hover { background: #3a5f9c; }
QFrame#doneHeader QDateEdit {
    background: #ffffff; color: #16233a; border: 1px solid #4a6ea8;
    border-radius: 3px; padding: 1px 4px; min-height: 16px; font-size: 8.8pt;
}
QTableWidget {
    background: #ffffff;
    alternate-background-color: #f5f8fc;
    gridline-color: #e1e6ee;
    border: 1px solid #b9c6da;
    border-radius: 2px;
    selection-background-color: #1e4f9e;
    selection-color: #ffffff;
}
QTableWidget::item:selected {
    background: #1e4f9e;
    color: #ffffff;
}
QHeaderView::section {
    background: #22385c;
    color: #ffffff;
    font-weight: 700;
    padding: 3px 4px;
    border: none;
    border-right: 1px solid #3a5684;
}
/* ---------------- 맨 아래 상태바 ---------------- */
QStatusBar#mainStatus {
    background: #16294a;
    color: #e8eef9;
    border-top: 1px solid #2c4a7a;
    min-height: 26px;
}
QStatusBar#mainStatus::item { border: none; }
QStatusBar#mainStatus QLabel { background: transparent; color: #e8eef9; }
QWidget#statusWrap { background: transparent; }
QLabel#statusKey { color: #b9cbe8; font-weight: 700; }
QLabel#statusText { color: #e8eef9; font-weight: 700; }
QLabel#statusBadge {
    background: #7a3b3b;
    color: #ffffff;
    border-radius: 3px;
    padding: 2px 10px;
    font-weight: 800;
}
QLabel#statusBadge[state="on"] { background: #1e8449; }
QLabel#statusBadge[state="off"] { background: #7a3b3b; }
QComboBox#statusFormat {
    background: #ffffff;
    color: #16233a;
    border: 1px solid #4b6a9a;
    border-radius: 3px;
    padding: 1px 4px;
    min-height: 16px;
}
QLabel#clockLabel {
    color: #d7ffe9;
    font-family: 'Consolas', 'DejaVu Sans Mono', 'Courier New', monospace;
    font-size: 11pt;
    font-weight: 700;
    background: #0b1a33;
    border: 1px solid #2c4a7a;
    border-radius: 3px;
    padding: 2px 10px;
}
"""

# 큰 계량 숫자 표시판 (이전 이름 호환용)
WEIGHT_DISPLAY_STYLE = """
QLabel#weightDisplay {
    background: transparent;
    color: #35ff7a;
    border: none;
    font-family: 'Consolas', 'DejaVu Sans Mono', 'Courier New', monospace;
    font-size: 46pt;
    font-weight: 800;
    padding: 0 4px 0 10px;
}
QLabel#weightUnit {
    background: transparent;
    color: #b8ffd4;
    border: none;
    font-family: 'Consolas', 'DejaVu Sans Mono', monospace;
    font-size: 19pt;
    font-weight: 800;
    padding: 0 10px 0 2px;
}
"""

BADGE_STYLES = {
    "ST": "background:#1e8449; color:white;",
    "US": "background:#ef6c00; color:white;",
    "OL": "background:#c62828; color:white;",
    "OFF": "background:#4b5a70; color:white;",
}

BADGE_TEXT = {"ST": "중량안정", "US": "불안정", "OL": "과부하", "OFF": "대기"}

ENTRY_STYLES = {
    "IN": "background:#d84315; color:white;",
    "OUT": "background:#3a4a63; color:white;",
}
