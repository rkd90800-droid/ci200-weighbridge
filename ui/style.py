# -*- coding: utf-8 -*-
"""PySide6 UI 스타일 — CAS 「계량 관리 V8.0」 고전 Windows 테마.

화면 배치 (사용자 사진 그대로)
------------------------------
- 상단 메뉴줄: 파일(F) | 기초자료(I) | 계량 현황(T)
- 좌측 34% 상단: 「1차 계량」 표 (일자·시간1·차량 번호·중량·승원)
- 좌측 34% 하단: 「계량 완료」 표 (시간2·순번·차량번호·1차중량·2차중량·실중량)
- 우측 상단: 1차 중량 / 2차 중량 / 실 중량 3단 큰 숫자 판 (파란 라벨 + 크림색 상자)
- 우측 중단: 2열 컴팩트 입력 폼 (분홍색 칸 4개, 단가·금액은 show_price=ON 일 때만)
- 우측 하단: 고전 베벨 버튼 2줄
    1차(F5) 2차(F6) 1회(F7) 취소(F4) 수동
    배차선택 2차->1차 1차삭제 차량등록 전표(P)
- 맨 아래 검정 LED 판: 노란 「중량」 + 빨간 7세그먼트 실시간 중량 + 시계/상태/트럭
"""

STYLE = """
/* ================= 기본 바탕 — 고전 윈도우 회색 ================= */
QMainWindow, QDialog, QWidget {
    background: #d4d0c8;
    color: #000000;
    font-family: 'Gulim', '굴림', 'Malgun Gothic', '맑은 고딕', 'Noto Sans CJK KR', sans-serif;
    font-size: 9pt;
}
QLabel { background: transparent; color: #000000; }
QToolTip {
    background: #ffffe1; color: #000000; border: 1px solid #000000; padding: 2px 4px;
}

/* ================= 메뉴줄 ================= */
QMenuBar {
    background: #d4d0c8;
    color: #000000;
    padding: 1px 2px;
    border-bottom: 1px solid #a8a49c;
    font-size: 9.5pt;
}
QMenuBar::item { background: transparent; padding: 2px 8px; }
QMenuBar::item:selected { background: #0a246a; color: #ffffff; }
QMenuBar::item:pressed { background: #0a246a; color: #ffffff; }
QMenu {
    background: #f4f2ee;
    border: 2px outset #d4d0c8;
    padding: 2px;
}
QMenu::item { padding: 4px 24px 4px 22px; background: transparent; color: #000000; }
QMenu::item:selected { background: #0a246a; color: #ffffff; }
QMenu::separator { height: 1px; background: #a8a49c; margin: 3px 6px; }

/* ================= 좌측 표 머리글 (파란 띠 + 노란 글씨) ================= */
QLabel#paneHeader {
    background: #1b358f;
    color: #f0e256;
    font-size: 12.5pt;
    font-weight: 900;
    padding: 1px 0;
    border: 1px solid #0b1c5c;
    letter-spacing: 1px;
}

/* ================= 고전 계량 표 ================= */
QTableWidget#classicTable {
    background: #f4f5dc;
    alternate-background-color: #f4f5dc;
    gridline-color: #b4b4a4;
    border: 2px groove #c8c4bc;
    selection-background-color: #0a55a8;
    selection-color: #ffffff;
    font-size: 9.5pt;
    outline: none;
}
QTableWidget#classicTable::item {
    padding: 0 4px;
    border: none;
}
QTableWidget#classicTable::item:selected {
    background: #0a55a8;
    color: #ffffff;
}
QTableWidget#classicTable QHeaderView {
    background: #d4d0c8;
}
QTableWidget#classicTable QHeaderView::section {
    background: #d8dcd0;
    color: #000000;
    font-size: 9.5pt;
    font-weight: 800;
    padding: 2px 3px;
    border: 1px solid;
    border-color: #ffffff #808080 #808080 #ffffff;
}
QTableWidget#classicTable QTableCornerButton::section {
    background: #d4d0c8;
    border: 1px solid;
    border-color: #ffffff #808080 #808080 #ffffff;
}
QTableWidget#classicTable QHeaderView::section:vertical {
    background: #d4d0c8;
    color: #000000;
    font-size: 8pt;
    font-weight: 700;
    padding: 0;
    border: 1px solid;
    border-color: #ffffff #808080 #808080 #ffffff;
}

/* ================= 우측 상단 3단 중량판 ================= */
QFrame#weightPanel {
    background: #d4d0c8;
    border: 2px groove #bcb8b0;
}
QFrame#weightBar { background: transparent; border: none; }
QLabel#weightBarLabel {
    background: #1b358f;
    color: #ffffff;
    font-size: 11pt;
    font-weight: 900;
    padding: 0;
    border: 1px solid #0b1c5c;
    letter-spacing: 1px;
}
QFrame#weightReadout {
    background: #f4f5dc;
    border: 2px solid;
    border-color: #808080 #ffffff #ffffff #808080;
}
QLineEdit#weightValue {
    background: transparent;
    border: none;
    color: #000000;
    font-family: 'Arial Black', 'Malgun Gothic', 'Noto Sans CJK KR', sans-serif;
    font-style: italic;
    font-weight: 900;
    font-size: 21pt;
    padding: 0 4px 0 6px;
    selection-background-color: #0a55a8;
    selection-color: #ffffff;
}
QLineEdit#weightValue:read-only { background: transparent; }
QLineEdit#weightValue[manual="true"] {
    background: #fff8cc;
    color: #1b358f;
}
QLabel#weightUnit {
    background: transparent;
    color: #000000;
    font-family: 'Arial Black', 'Malgun Gothic', 'Noto Sans CJK KR', sans-serif;
    font-style: italic;
    font-weight: 900;
    font-size: 13pt;
    padding: 0 8px 0 2px;
}

/* ================= 우측 중단 입력 폼 ================= */
QFrame#formPanel {
    background: #d4d0c8;
    border: 2px groove #bcb8b0;
}
QLabel#fieldLabel {
    background: #9eb8e2;
    color: #000000;
    font-size: 9.5pt;
    font-weight: 800;
    padding: 1px 3px;
    border: 1px solid;
    border-color: #c8daf4 #5a7fb8 #5a7fb8 #c8daf4;
}
QLabel#fieldLabelSmall {
    background: #9eb8e2;
    color: #000000;
    font-size: 8.5pt;
    font-weight: 800;
    padding: 1px 2px;
    border: 1px solid;
    border-color: #c8daf4 #5a7fb8 #5a7fb8 #c8daf4;
}
QLineEdit#pinkEdit {
    background: #f6dde2;
    color: #000000;
    border: 2px solid;
    border-color: #808080 #ffffff #ffffff #808080;
    padding: 0 4px;
    min-height: 18px;
    font-size: 9.5pt;
    font-weight: 700;
    selection-background-color: #0a55a8;
    selection-color: #ffffff;
}
QLineEdit#whiteEdit, QDateEdit#whiteEdit, QComboBox#whiteEdit, QLineEdit#plainEdit {
    background: #ffffff;
    color: #000000;
    border: 2px solid;
    border-color: #808080 #ffffff #ffffff #808080;
    padding: 0 4px;
    min-height: 18px;
    font-size: 9.5pt;
    selection-background-color: #0a55a8;
    selection-color: #ffffff;
}
QLineEdit#whiteEdit[readOnly="true"] { background: #f0f0e8; }
QDateEdit#whiteEdit::drop-down { width: 16px; border: none; }
QLineEdit#plainEdit { min-height: 48px; }
QPlainTextEdit#plainEdit {
    background: #ffffff;
    color: #000000;
    border: 2px solid;
    border-color: #808080 #ffffff #ffffff #808080;
    padding: 2px 4px;
    font-size: 9.5pt;
    selection-background-color: #0a55a8;
    selection-color: #ffffff;
}
QComboBox#whiteEdit QAbstractItemView {
    background: #ffffff;
    color: #000000;
    selection-background-color: #0a246a;
    selection-color: #ffffff;
    border: 1px solid #808080;
}
/* 차량 번호 클릭 드롭다운 — V8.0 분홍색 칸(#f6dde2)과 같은 색 */
QListView#vehiclePopup {
    background: #f6dde2;
    color: #000000;
    border: 1px solid #808080;
    font-size: 9.5pt;
    font-weight: 700;
    selection-background-color: #0a55a8;
    selection-color: #ffffff;
}
QLineEdit#amountBox {
    background: #f4f4f0;
    color: #000000;
    border: 2px solid;
    border-color: #808080 #ffffff #ffffff #808080;
    padding: 0 4px;
    min-height: 18px;
    font-weight: 800;
}
QLabel#amountBox {
    background: #f4f4f0;
    color: #000000;
    border: 2px solid;
    border-color: #808080 #ffffff #ffffff #808080;
    padding: 0 4px;
    min-height: 16px;
    font-weight: 800;
}

/* ================= 고전 베벨 버튼 ================= */
QPushButton#classicBtn {
    background: #d4d0c8;
    color: #000000;
    border: 2px solid;
    border-color: #ffffff #6b6b6b #6b6b6b #ffffff;
    padding: 2px 4px;
    font-size: 9pt;
    font-weight: 700;
    min-height: 20px;
}
QPushButton#classicBtn:hover { background: #e0dcd4; }
QPushButton#classicBtn:pressed {
    border-color: #6b6b6b #ffffff #ffffff #6b6b6b;
    padding: 3px 3px 1px 5px;
}
QPushButton#classicBtn:disabled { color: #808080; }
QPushButton#classicBtn:checked {
    background: #b8c4dc;
    border-color: #6b6b6b #ffffff #ffffff #6b6b6b;
    color: #0a246a;
    padding: 3px 3px 1px 5px;
}
QPushButton#measureBtn {
    background: #d4d0c8;
    color: #000000;
    border: 2px solid;
    border-color: #ffffff #6b6b6b #6b6b6b #ffffff;
    padding: 4px 8px;
    font-size: 10pt;
    font-weight: 900;
    min-height: 24px;
}
QPushButton#measureBtn:hover { background: #e0dcd4; }
QPushButton#measureBtn:pressed {
    border-color: #6b6b6b #ffffff #ffffff #6b6b6b;
    padding: 5px 7px 3px 9px;
}

/* ================= 우측 하단 버튼 줄 ================= */
QFrame#buttonPanel {
    background: #d4d0c8;
    border: 2px groove #bcb8b0;
}

/* ================= 맨 아래 검정 LED 판 ================= */
QFrame#ledBar {
    background: #050505;
    border: none;
}
QLabel#ledTitle {
    background: transparent;
    color: #e2d848;
    font-family: 'Gulim', '굴림', 'Malgun Gothic', 'Noto Sans CJK KR', sans-serif;
    font-size: 24pt;
    font-weight: 900;
    padding: 0 4px 0 12px;
    letter-spacing: 2px;
}
QFrame#ledRight {
    background: #050505;
    border: 1px solid #2a2a2a;
}
QFrame#ledTimeBox {
    background: #050505;
    border: 1px solid #2a2a2a;
}
QFrame#ledStatusBox {
    background: #0b0b0b;
    border: 1px solid #2a2a2a;
}
QLabel#ledMode {
    background: transparent;
    color: #c82020;
    font-family: 'Consolas', 'DejaVu Sans Mono', monospace;
    font-size: 7.5pt;
    font-weight: 700;
}
QFrame#stabBar {
    background: #3a1010;
    border: 1px solid #5a1a1a;
}

/* ================= 대화상자 공통 (환경설정·보고서·차량등록 등) ================= */
QGroupBox {
    background: #d4d0c8;
    border: 2px groove #bcb8b0;
    margin-top: 10px;
    padding: 8px 6px 6px 6px;
    font-weight: 800;
}
QGroupBox::title {
    subcontrol-origin: margin;
    left: 10px;
    padding: 0 4px;
    color: #000000;
}
QLineEdit, QComboBox, QDateEdit, QSpinBox, QDoubleSpinBox, QPlainTextEdit {
    background: #ffffff;
    color: #000000;
    border: 2px solid;
    border-color: #808080 #ffffff #ffffff #808080;
    padding: 1px 4px;
    min-height: 18px;
    selection-background-color: #0a55a8;
    selection-color: #ffffff;
}
QLineEdit:read-only { background: #f0f0e8; }
QPushButton {
    background: #d4d0c8;
    color: #000000;
    border: 2px solid;
    border-color: #ffffff #6b6b6b #6b6b6b #ffffff;
    padding: 3px 10px;
    font-weight: 700;
    min-height: 18px;
}
QPushButton:hover { background: #e0dcd4; }
QPushButton:pressed { border-color: #6b6b6b #ffffff #ffffff #6b6b6b; }
QPushButton:disabled { color: #808080; }
QCheckBox { background: transparent; spacing: 5px; }
QTableWidget {
    background: #ffffff;
    gridline-color: #b4b4a4;
    border: 2px groove #c8c4bc;
    selection-background-color: #0a55a8;
    selection-color: #ffffff;
}
QHeaderView::section {
    background: #d8dcd0;
    color: #000000;
    font-weight: 700;
    padding: 2px 4px;
    border: 1px solid;
    border-color: #ffffff #808080 #808080 #ffffff;
}

/* ================= 통신 설정 대화상자 안의 CommBar ================= */
QFrame#commBar {
    background: #d4d0c8;
    border: 2px groove #bcb8b0;
}
#commBar QLabel { background: transparent; }
QFrame#commBar QPushButton {
    background: #d4d0c8;
    border: 2px solid;
    border-color: #ffffff #6b6b6b #6b6b6b #ffffff;
    padding: 2px 8px;
    font-weight: 700;
}
QFrame#commBar QPushButton:checked {
    border-color: #6b6b6b #ffffff #ffffff #6b6b6b;
    background: #b8c4dc;
    color: #0a246a;
}
QFrame#commBar QComboBox {
    background: #ffffff;
    border: 2px solid;
    border-color: #808080 #ffffff #ffffff #808080;
    padding: 0 4px;
    min-height: 18px;
}
"""

# 큰 계량 숫자 표시판 (이전 이름 호환용 — 새 화면에는 쓰지 않음)
WEIGHT_DISPLAY_STYLE = ""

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

# LED 판 색
LED_YELLOW = "#e2d848"
LED_RED = "#ff1a1a"
LED_RED_DIM = "#3a0a0a"
LED_TIME_RED = "#c82020"
