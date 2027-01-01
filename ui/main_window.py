# -*- coding: utf-8 -*-
"""CI-200 차량 계근(계근대) 프로그램 메인 창 — CAS 계량관리 v8.0 방식.

화면 배치
---------
- 상단: 메뉴/탭줄(차량계량 · 보고서/검색 · 환경설정) + 타이틀 배너(회사명 자동 반영)
        + 얇은 통신/장비 바(COM 포트 · 속도 · [연결] · [시뮬레이터])
- 차량계량 화면 (좌 38% : 우 62%)
  · 좌측 상단: 「1차계량 완료 (체류)」 목록 + `체류 N건` 배지 + [수정] [삭제] [새로고침]
               행을 클릭하면 폼에 채워지고 `2차 대기` 모드로 바뀐다.
  · 좌측 중단: 「차량정보」 입력 폼
               분홍색 필수 칸(차량번호 · 품명 · 거래처) + 기사명 · 감량(%)/감량중량 · 비고
               (환경설정 show_price='1' 일 때만 단가 · 금액 칸이 보인다)
  · 좌측 하단: 1차(공차)중량 / 2차(영차)중량 / 실중량 박스 (수동 ON 일 때 1·2차 중량 직접 입력)
               버튼 [1차(F5)] [2차(F6)] [수동] [계량(F8)] / [전표 출력] [PDF] [초기화]
  · 우측 상단: 현황 3단(체류차량 수 · 금일 계량수 · 금일 계량 총량)
               + TX/RX·연결·ST·US·OL LED 램프 + 초대형 LED 중량판(차량진입/중량안정)
  · 우측 하단: 「계량완료내역」 표 + [수정] [전표 재발행] [삭제] + 계량 일자 [조회: 기간조회] [엑셀]
- 맨 아래 상태바: CI-200 연결 배지 · 체류 데이터 N건 · 양식(기본 A4 3연식) · 실시간 시계

계량 흐름 (CAS 계량관리 프로그램 사용 방법)
--------------------------------------------
1차계량 : [1차(F5)] → 분홍색 차량번호·품명·거래처 입력 → [계량(F8)]
2차계량 : 좌측 상단 체류 목록에서 차량 클릭 → [2차(F6)] → [계량(F8)]
          → 완료 후 계량증명서 자동 출력 (환경설정 auto_print, 기본 ON)
1회계량 : [수동] → 1차중량·2차중량 직접 입력 → [계량(F8)] → 완료 후 전표 자동 출력

단가·금액은 환경설정 show_price 가 '1' 일 때만 화면·표·계량증명서·엑셀에 표시한다.
기본값은 '0'(숨김) 이며, DB 의 unit_price / price_unit / amount 컬럼은 그대로 유지한다.
"""

from __future__ import annotations

import os
import queue
from datetime import datetime
from typing import Any, Dict, List, Optional

from PySide6.QtCore import QDate, Qt, QTimer, QStringListModel
from PySide6.QtGui import QKeySequence, QShortcut
from PySide6.QtWidgets import (
    QAbstractItemView, QCheckBox, QComboBox, QCompleter, QDateEdit, QDialog,
    QDialogButtonBox, QFileDialog, QFormLayout, QFrame, QGridLayout, QGroupBox,
    QHBoxLayout, QHeaderView, QLabel, QLineEdit, QMainWindow, QMessageBox,
    QPushButton, QStackedWidget, QTabBar, QTableWidget, QTableWidgetItem,
    QVBoxLayout, QWidget,
)

import exporter
from ci200_protocol import BAUDRATE_TABLE, CI200Frame, SerialReader
from database import (
    STATUS_DONE, STATUS_WAITING, Database, calc_final_net, calc_loss_weight,
    calc_net_weight, convert_weight,
)
from simulator import Simulator
from ui.style import STYLE
from ui.weight_panel import CommBar, LampPanel, StatusColumn, WeightBanner

TAB_MAIN = 0          # 차량계량
TAB_REPORT = 1        # 보고서/검색 (상세 검색·엑셀·목록 인쇄)
TAB_SETTINGS = 2      # 환경설정
TAB_TITLES = ["차량계량", "보고서/검색", "환경설정"]

# 계량 모드
MODE_FIRST = "first"      # 1차 대기
MODE_SECOND = "second"    # 2차 대기
MODE_MANUAL = "manual"    # 수동 입력 (1회계량)
MODE_TEXT = {
    MODE_FIRST: "1차 대기",
    MODE_SECOND: "2차 대기",
    MODE_MANUAL: "수동 입력",
}

# 좌측 상단 1차계량 완료(체류) 차량 목록 머리글
WAITING_HEADERS = ["No", "차량번호", "품명", "거래처", "1차중량", "1차시각"]
# 계량완료내역(2차 계량 완료) 기본 머리글 — 단가·금액 열은 show_price=ON 일 때만 붙는다
DONE_HEADERS = [
    "No", "계량일자", "차량번호", "공차시간", "공차중량",
    "영차시간", "영차중량", "실중량", "거래처", "품목",
]
PRICE_HEADERS = ["단가", "금액"]

PRINT_FORMAT_LABELS = {
    "A4_3": "A4 3연식(가로)",
    "80mm": "80mm 영수증",
    "A4": "A4 1매(세로)",
}


def done_headers(show_price: bool) -> List[str]:
    """완료 내역·보고서 표 머리글 (show_price=ON 이면 단가·금액 열 포함)."""
    return list(DONE_HEADERS) + (list(PRICE_HEADERS) if show_price else [])


def _parse_number(text: str) -> Optional[float]:
    """'25,000' / '25000.5' -> float. 빈 문자열은 0. 잘못된 값은 None."""
    t = (text or "").strip().replace(",", "").replace(" ", "")
    if t in ("", "--", "1회"):
        return None if t != "" else 0.0
    try:
        return float(t)
    except ValueError:
        return None


def _fmt_compact(value: Any, digits: int = 1) -> str:
    """표·칸 안에서 쓰는 숫자 표기 (12450.0 -> 12,450.0)."""
    if value is None:
        return "-"
    try:
        v = float(value)
    except (TypeError, ValueError):
        return str(value)
    if digits <= 0:
        return f"{v:,.0f}"
    return f"{v:,.{digits}f}"


def _fmt_weight_trim(value: Any) -> str:
    """중량 표기: 정수면 정수로(2,510), 아니면 소수 최대 3자리(뒤 0 제거)."""
    if value is None:
        return "-"
    try:
        v = float(value)
    except (TypeError, ValueError):
        return str(value)
    if abs(v - round(v)) < 1e-9:
        return f"{v:,.0f}"
    return f"{v:,.3f}".rstrip("0").rstrip(".")


def _fmt_pct(value: Any) -> str:
    try:
        v = float(value or 0)
    except (TypeError, ValueError):
        return "0"
    if abs(v - round(v)) < 1e-9:
        return f"{int(round(v))}"
    return f"{v:.2f}".rstrip("0").rstrip(".")


def _hm(value: Any) -> str:
    """'YYYY-MM-DD HH:MM:SS' -> 'HH:MM'. 없으면 '--:--'."""
    if not value:
        return "--:--"
    s = str(value)
    if len(s) >= 16 and s[4] == "-" and s[13] == ":":
        return s[11:16]
    return s


def _hms(value: Any) -> str:
    """'YYYY-MM-DD HH:MM:SS' -> 'HH:MM:SS'. 없으면 '--:--:--'."""
    if not value:
        return "--:--:--"
    s = str(value)
    if len(s) >= 19 and s[4] == "-" and s[13] == ":":
        return s[11:19]
    if len(s) >= 16 and s[4] == "-" and s[13] == ":":
        return s[11:16] + ":00"
    return s


def _day(value: Any) -> str:
    """'YYYY-MM-DD HH:MM:SS' -> 'YYYY-MM-DD'."""
    if not value:
        return ""
    return str(value)[:10]


class _EditDialog(QDialog):
    """완료 기록 계량 수정 대화상자 (차량·거래처·품목·기사·현장·비고·감량·중량·단가)."""

    def __init__(self, rec: Dict[str, Any], parent: Optional[QWidget] = None,
                 show_price: bool = False):
        super().__init__(parent)
        self._rec = rec
        self._single = bool(rec.get("single_shot"))
        self._waiting = rec.get("status") == STATUS_WAITING
        self._show_price = bool(show_price)
        self.setWindowTitle(f"차량정보 수정 — {rec.get('weigh_no', '')}")
        self.setMinimumWidth(420)
        form = QFormLayout(self)
        form.setHorizontalSpacing(10)
        form.setVerticalSpacing(6)

        self.vehicle = QLineEdit(rec.get("vehicle_no") or "")
        self.customer = QLineEdit(rec.get("customer") or "")
        self.item = QLineEdit(rec.get("item") or "")
        self.driver = QLineEdit(rec.get("driver") or "")
        self.site = QLineEdit(rec.get("site") or "")
        self.note = QLineEdit(rec.get("note") or "")
        self.loss_pct = QLineEdit(_fmt_pct(rec.get("loss_pct") or 0))
        self.w1 = QLineEdit(_fmt_compact(rec.get("first_weight"), 1))
        w2_val = 0.0 if (self._single or self._waiting) else (rec.get("second_weight") or 0)
        self.w2 = QLineEdit(_fmt_compact(w2_val, 1))
        self.unit_price = QLineEdit(_fmt_weight_trim(rec.get("unit_price") or 0))
        if self._single or self._waiting:
            self.w2.setReadOnly(True)
        self.loss_pct.setToolTip("0~100 (%)")
        self.w1.setToolTip("1차(공차) 중량")
        self.w2.setToolTip("2차(영차) 중량")
        self.unit_price.setToolTip("단가 (원) — 실중량 x 단가로 금액을 다시 계산합니다")

        form.addRow("차량번호", self.vehicle)
        form.addRow("품목", self.item)
        form.addRow("거래처", self.customer)
        form.addRow("기사명", self.driver)
        form.addRow("소재지 / 현장", self.site)
        form.addRow("1차(공차) 중량", self.w1)
        form.addRow("2차(영차) 중량", self.w2)
        form.addRow("감량 (%)", self.loss_pct)
        if self._show_price:
            form.addRow("단가 (원)", self.unit_price)
        form.addRow("비고", self.note)

        self._buttons = QDialogButtonBox(
            QDialogButtonBox.StandardButton.Ok | QDialogButtonBox.StandardButton.Cancel
        )
        self._buttons.button(QDialogButtonBox.StandardButton.Ok).setText("저장")
        self._buttons.button(QDialogButtonBox.StandardButton.Cancel).setText("취소")
        self._buttons.accepted.connect(self.accept)
        self._buttons.rejected.connect(self.reject)
        form.addRow(self._buttons)

    def values(self) -> Optional[Dict[str, Any]]:
        w1 = _parse_number(self.w1.text())
        w2 = 0.0 if self._single else _parse_number(self.w2.text())
        pct = _parse_number(self.loss_pct.text())
        price = _parse_number(self.unit_price.text()) if self._show_price else 0.0
        if w1 is None or w1 < 0 or w2 is None or w2 < 0:
            return None
        if pct is None or price is None or price < 0:
            return None
        pct = max(0.0, min(100.0, float(pct)))
        if not self.vehicle.text().strip():
            return None
        out = {
            "vehicle_no": self.vehicle.text().strip(),
            "customer": self.customer.text().strip(),
            "item": self.item.text().strip(),
            "driver": self.driver.text().strip(),
            "site": self.site.text().strip(),
            "note": self.note.text().strip(),
            "loss_pct": pct,
            "first_weight": float(w1),
            "second_weight": float(w2),
        }
        if self._show_price:
            out["unit_price"] = float(price)
        if self._waiting:
            out.pop("second_weight", None)
        return out

    def accept(self):  # noqa: D401
        if not self.vehicle.text().strip():
            QMessageBox.warning(self, "차량번호", "차량번호를 입력하세요.")
            return
        if self.values() is None:
            QMessageBox.warning(
                self, "입력 확인",
                "1차/2차 중량과 감량(%)을 0 이상의 숫자로 입력하세요.",
            )
            return
        super().accept()


class MainWindow(QMainWindow):
    def __init__(self, db: Database, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.db = db
        self._queue: "queue.Queue[tuple]" = queue.Queue(maxsize=1000)
        self._reader: Optional[SerialReader] = None
        self._sim: Optional[Simulator] = None
        self._last_frame: Optional[CI200Frame] = None
        self._selected_waiting_id: Optional[int] = None
        self._current_record: Optional[Dict[str, Any]] = None
        self._search_results: List[Dict[str, Any]] = []
        self._done_rows: List[Dict[str, Any]] = []
        self._settings_loading = False
        self._units = {"first": "kg", "second": "kg"}
        self.mode = MODE_FIRST
        self.show_price = self._bool_setting("show_price", False)
        self.auto_print = self._bool_setting("auto_print", True)
        self._shortcuts: List[QShortcut] = []

        self.setWindowTitle("CI-200 차량 계량 관리 — 전자저울 전북총판")
        self.resize(1440, 900)
        self.setMinimumSize(1200, 760)
        self.setStyleSheet(STYLE)

        self._build_ui()
        self._install_shortcuts()
        self._wire_signals()
        self._load_settings_into_form()
        self._apply_show_price(refresh=False)
        self._refresh_ports(initial=True)
        self._refresh_completers()
        self._set_default_report_range()
        self._update_clock()
        self._clear_form(silent=True)
        self._set_mode(MODE_FIRST)
        self.refresh_waiting()
        self.refresh_done()
        self._on_report_search(silent=True)
        self._sync_form()

        # 프레임 수신 폴링 타이머 (시리얼 스레드/시뮬레이터 스레드 -> GUI 스레드)
        self._timer = QTimer(self)
        self._timer.setInterval(50)
        self._timer.timeout.connect(self._on_tick)
        self._timer.start()

        # 실시간 날짜·시계 (1초마다)
        self._clock_timer = QTimer(self)
        self._clock_timer.setInterval(1000)
        self._clock_timer.timeout.connect(self._update_clock)
        self._clock_timer.start()

        self.statusBar().showMessage(
            f"준비 완료 — DB: {os.path.abspath(self.db.path)}"
        )

    # ================================================================== #
    # 설정값 도우미
    # ================================================================== #
    def _bool_setting(self, key: str, default: bool = False) -> bool:
        raw = self.db.get_setting(key) if self.db is not None else None
        if raw is None:
            return default
        return str(raw).strip().lower() in ("1", "true", "yes", "on", "y")

    def _apply_settings_flags(self) -> None:
        self.show_price = self._bool_setting("show_price", False)
        self.auto_print = self._bool_setting("auto_print", True)

    # ================================================================== #
    # UI 구성
    # ================================================================== #
    def _build_ui(self) -> None:
        central = QWidget()
        self.setCentralWidget(central)
        root = QVBoxLayout(central)
        root.setContentsMargins(0, 0, 0, 0)
        root.setSpacing(0)

        root.addWidget(self._build_header())

        self.comm = CommBar()
        root.addWidget(self.comm)

        self.stack = QStackedWidget()
        self.stack.addWidget(self._build_main_page())
        self.stack.addWidget(self._build_report_page())
        self.stack.addWidget(self._build_settings_page())
        root.addWidget(self.stack, 1)

        self._build_status_bar()

    # ------------------------------------------------------------------ #
    def _build_status_bar(self) -> None:
        """맨 아래 상태바 — CI-200 연결 배지 · 체류 데이터 건수 · 양식 · 실시간 시계."""
        sb = self.statusBar()
        sb.setObjectName("mainStatus")
        sb.setSizeGripEnabled(False)
        wrap = QWidget()
        wrap.setObjectName("statusWrap")
        h = QHBoxLayout(wrap)
        h.setContentsMargins(6, 2, 6, 2)
        h.setSpacing(10)

        self.conn_title = QLabel("CI-200 연결")
        self.conn_title.setObjectName("statusKey")
        h.addWidget(self.conn_title)

        self.conn_badge = QLabel("미연결")
        self.conn_badge.setObjectName("statusBadge")
        self.conn_badge.setProperty("state", "off")
        h.addWidget(self.conn_badge)

        self.status_waiting = QLabel("체류 데이터 0건")
        self.status_waiting.setObjectName("statusText")
        h.addWidget(self.status_waiting)

        h.addStretch(1)

        fmt_lbl = QLabel("양식")
        fmt_lbl.setObjectName("statusKey")
        h.addWidget(fmt_lbl)
        self.print_format_combo = QComboBox()
        self.print_format_combo.setObjectName("statusFormat")
        self.print_format_combo.addItem("A4 3연식(가로)", "A4_3")
        self.print_format_combo.addItem("80mm", "80mm")
        self.print_format_combo.addItem("A4 1매", "A4")
        self.print_format_combo.setMaximumWidth(140)
        self.print_format_combo.setToolTip("계량증명서 인쇄 양식 (기본 A4 가로 3연식)")
        h.addWidget(self.print_format_combo)

        self.clock_label = QLabel("")
        self.clock_label.setObjectName("clockLabel")
        self.clock_label.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.clock_label.setToolTip("실시간 날짜·시각")
        h.addWidget(self.clock_label)

        sb.addPermanentWidget(wrap, 0)

    def _set_conn_badge(self, connected: bool) -> None:
        self.conn_badge.setText("정상" if connected else "미연결")
        self.conn_badge.setProperty("state", "on" if connected else "off")
        self.conn_badge.style().unpolish(self.conn_badge)
        self.conn_badge.style().polish(self.conn_badge)

    # ------------------------------------------------------------------ #
    def _build_header(self) -> QWidget:
        hdr = QFrame()
        hdr.setObjectName("headerBar")
        v = QVBoxLayout(hdr)
        v.setContentsMargins(0, 0, 0, 0)
        v.setSpacing(0)

        menu = QFrame()
        menu.setObjectName("menuBar")
        mh = QHBoxLayout(menu)
        mh.setContentsMargins(10, 0, 10, 0)
        mh.setSpacing(4)

        self.tab_bar = QTabBar()
        self.tab_bar.setObjectName("mainTabs")
        self.tab_bar.setExpanding(False)
        self.tab_bar.setDrawBase(False)
        for t in TAB_TITLES:
            self.tab_bar.addTab(t)
        mh.addWidget(self.tab_bar)
        mh.addStretch(1)
        v.addWidget(menu)

        title = QFrame()
        title.setObjectName("titleBanner")
        th = QHBoxLayout(title)
        th.setContentsMargins(14, 3, 14, 5)
        th.setSpacing(8)
        self.title_label = QLabel("전자저울 전북총판 차량계량 관리 시스템")
        self.title_label.setObjectName("appTitle")
        th.addWidget(self.title_label)
        th.addStretch(1)
        self.title_sub = QLabel("CAS CI-200")
        self.title_sub.setObjectName("titleSub")
        th.addWidget(self.title_sub)
        v.addWidget(title)
        return hdr

    def _apply_title(self) -> None:
        """타이틀 배너에 환경설정의 회사명을 반영한다."""
        company = (self.db.get_setting("company_name") or "").strip() or "전자저울 전북총판"
        self.title_label.setText(f"{company} 차량계량 관리 시스템")
        self.setWindowTitle(f"{company} 차량계량 관리 시스템 — CI-200")

    def _update_clock(self) -> None:
        self.clock_label.setText(datetime.now().strftime("%Y-%m-%d %H:%M:%S"))

    # ------------------------------------------------------------------ #
    def _build_main_page(self) -> QWidget:
        """차량계량 화면 — 좌(체류 목록 + 차량정보/버튼) 38% : 우(현황·LED / 계량완료내역) 62%."""
        page = QWidget()
        lay = QHBoxLayout(page)
        lay.setContentsMargins(8, 6, 8, 6)
        lay.setSpacing(8)

        left = QWidget()
        self.left_panel = left
        lv = QVBoxLayout(left)
        lv.setContentsMargins(0, 0, 0, 0)
        lv.setSpacing(6)
        lv.addWidget(self._build_waiting_section(), 3)
        self.vehicle_panel = self._build_vehicle_panel()
        lv.addWidget(self.vehicle_panel, 10)
        lay.addWidget(left, 38)

        right = QWidget()
        self.right_panel = right
        rv = QVBoxLayout(right)
        rv.setContentsMargins(0, 0, 0, 0)
        rv.setSpacing(6)

        top = QHBoxLayout()
        top.setContentsMargins(0, 0, 0, 0)
        top.setSpacing(6)
        self.status_col = StatusColumn()
        top.addWidget(self.status_col, 0)
        self.mini_waiting = self.status_col.waiting_value
        self.mini_done = self.status_col.done_value
        self.mini_net = self.status_col.net_value

        self.lamps = LampPanel()
        top.addWidget(self.lamps, 0)

        self.banner = WeightBanner()
        self.panel = self.banner        # 이전 코드 호환용 이름
        top.addWidget(self.banner, 1)
        rv.addLayout(top, 0)

        rv.addWidget(self._build_done_section(), 1)

        lay.addWidget(right, 62)
        return page

    @staticmethod
    def _form_label(text: str, required: bool = False) -> QLabel:
        q = QLabel(text)
        q.setObjectName("reqLabel" if required else "formLabel")
        q.setAlignment(Qt.AlignmentFlag.AlignCenter)
        return q

    # ------------------------------------------------------------------ #
    def _build_waiting_section(self) -> QFrame:
        """좌측 상단 — 1차계량 완료(체류) 차량 목록 + 체류 N건 배지 + 수정/삭제/새로고침."""
        panel = QFrame()
        panel.setObjectName("waitingPanel")
        panel.setMinimumHeight(132)
        v = QVBoxLayout(panel)
        v.setContentsMargins(0, 0, 0, 0)
        v.setSpacing(0)

        head = QFrame()
        head.setObjectName("waitingHeader")
        hh = QHBoxLayout(head)
        hh.setContentsMargins(10, 4, 8, 4)
        hh.setSpacing(5)
        htitle = QLabel("1차계량 완료 (체류)")
        htitle.setObjectName("waitingHeaderTitle")
        hh.addWidget(htitle)
        self.waiting_count_badge = QLabel("체류 0건")
        self.waiting_count_badge.setObjectName("countBadge")
        self.waiting_count_badge.setToolTip("1차 계량을 마치고 아직 출차(2차)하지 않은 차량 수")
        hh.addWidget(self.waiting_count_badge)
        hh.addStretch(1)

        self.waiting_edit_btn = QPushButton("수정")
        self.waiting_edit_btn.setObjectName("compactBtn")
        self.waiting_edit_btn.setToolTip("선택한 체류차량의 차량정보·1차 중량을 고칩니다")
        self.waiting_delete_btn = QPushButton("삭제")
        self.waiting_delete_btn.setObjectName("compactBtn")
        self.waiting_delete_btn.setToolTip("선택한 체류차량의 1차(공차) 데이터를 삭제합니다 (되돌릴 수 없음)")
        self.waiting_refresh_btn = QPushButton("새로고침")
        self.waiting_refresh_btn.setObjectName("compactBtn")
        self.waiting_refresh_btn.setToolTip("체류차량·계량완료내역을 다시 읽습니다")
        hh.addWidget(self.waiting_edit_btn)
        hh.addWidget(self.waiting_delete_btn)
        hh.addWidget(self.waiting_refresh_btn)
        v.addWidget(head)

        body = QWidget()
        bv = QVBoxLayout(body)
        bv.setContentsMargins(6, 5, 6, 6)
        bv.setSpacing(4)

        self.waiting_table = QTableWidget(0, len(WAITING_HEADERS))
        self.waiting_table.setHorizontalHeaderLabels(WAITING_HEADERS)
        self._setup_table(self.waiting_table)
        self.waiting_table.verticalHeader().setDefaultSectionSize(24)
        wh = self.waiting_table.horizontalHeader()
        for i in range(len(WAITING_HEADERS)):
            wh.setSectionResizeMode(i, QHeaderView.ResizeMode.ResizeToContents)
        wh.setSectionResizeMode(2, QHeaderView.ResizeMode.Stretch)   # 품명
        wh.setSectionResizeMode(3, QHeaderView.ResizeMode.Stretch)   # 거래처
        bv.addWidget(self.waiting_table, 1)
        v.addWidget(body, 1)
        return panel

    # ------------------------------------------------------------------ #
    def _build_vehicle_panel(self) -> QFrame:
        """좌측 중단·하단 — 「차량정보」 입력 폼 + 계량 박스 + 동작 버튼."""
        panel = QFrame()
        panel.setObjectName("vehiclePanel")
        panel.setMinimumWidth(360)
        panel.setMaximumWidth(560)
        outer = QVBoxLayout(panel)
        outer.setContentsMargins(0, 0, 0, 0)
        outer.setSpacing(0)

        head = QFrame()
        head.setObjectName("panelHeader")
        hh = QHBoxLayout(head)
        hh.setContentsMargins(10, 4, 8, 4)
        hh.setSpacing(6)
        htitle = QLabel("차량정보")
        htitle.setObjectName("panelHeaderTitle")
        hh.addWidget(htitle)
        hh.addStretch(1)
        self.mode_label = QLabel("● 1차 대기")
        self.mode_label.setObjectName("modeBadge")
        self.mode_label.setProperty("mode", MODE_FIRST)
        self.mode_label.setToolTip("현재 계량 모드 — 1차 대기 / 2차 대기 / 수동 입력")
        hh.addWidget(self.mode_label)
        outer.addWidget(head)

        body = QWidget()
        bv = QVBoxLayout(body)
        bv.setContentsMargins(8, 6, 8, 7)
        bv.setSpacing(5)

        g = QGridLayout()
        g.setContentsMargins(0, 0, 0, 0)
        g.setHorizontalSpacing(5)
        g.setVerticalSpacing(4)

        self.date_edit = QDateEdit(QDate.currentDate())
        self.date_edit.setCalendarPopup(True)
        self.date_edit.setDisplayFormat("yyyy-MM-dd")
        self.date_edit.setObjectName("formEdit")

        # ---- 분홍색 필수 입력 칸: 차량번호 · 품명 · 거래처 -------------------
        self.vehicle_edit = QLineEdit()
        self.vehicle_edit.setObjectName("vehicleEdit")
        self.vehicle_edit.setProperty("required", "true")
        self.vehicle_edit.setPlaceholderText("차량번호 (필수)")
        self.vehicle_edit.setToolTip("분홍색 필수 칸 — 차량번호 (예: 1234 / 82가1234)")

        self.item_edit = QLineEdit()
        self.item_edit.setObjectName("reqEdit")
        self.item_edit.setProperty("required", "true")
        self.item_edit.setPlaceholderText("품명 (필수)")
        self.item_edit.setToolTip("분홍색 필수 칸 — 품명 (예: 고철, 모래)")

        self.customer_edit = QLineEdit()
        self.customer_edit.setObjectName("reqEdit")
        self.customer_edit.setProperty("required", "true")
        self.customer_edit.setPlaceholderText("거래처 (필수)")
        self.customer_edit.setToolTip("분홍색 필수 칸 — 거래처 (예: 한국철강)")

        self.driver_edit = QLineEdit()
        self.driver_edit.setObjectName("formEdit")
        self.driver_edit.setPlaceholderText("기사명 (선택)")

        self.loss_pct_edit = QLineEdit("0")
        self.loss_pct_edit.setObjectName("lossPctEdit")
        self.loss_pct_edit.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.loss_pct_edit.setMaximumWidth(44)
        self.loss_pct_edit.setToolTip("감량 비율 (%) — 0~100, 기본 0")

        self.loss_weight_label = QLabel("0 kg")
        self.loss_weight_label.setObjectName("lossWeightLabel")
        self.loss_weight_label.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.loss_weight_label.setMinimumWidth(70)
        self.loss_weight_label.setToolTip("감량중량 = |1차-2차| x 감량%")

        self.note_edit = QLineEdit()
        self.note_edit.setObjectName("formEdit")
        self.note_edit.setPlaceholderText("비고 (선택)")

        loss_cell = QWidget()
        lh = QHBoxLayout(loss_cell)
        lh.setContentsMargins(0, 0, 0, 0)
        lh.setSpacing(3)
        lh.addWidget(self.loss_pct_edit, 0)
        pct_lbl = QLabel("%")
        pct_lbl.setStyleSheet("background:transparent; font-weight:800; color:#44506a;")
        lh.addWidget(pct_lbl, 0)
        lh.addWidget(self.loss_weight_label, 1)

        form_rows = [
            ("계량일자", self.date_edit, False),
            ("차량번호", self.vehicle_edit, True),
            ("품명", self.item_edit, True),
            ("거래처", self.customer_edit, True),
            ("기사명", self.driver_edit, False),
            ("감량(%)", loss_cell, False),
            ("비고", self.note_edit, False),
        ]
        for r, (label, widget, req) in enumerate(form_rows):
            lab = self._form_label(label, required=req)
            lab.setFixedWidth(62)
            g.addWidget(lab, r, 0)
            g.addWidget(widget, r, 1)
        g.setColumnStretch(1, 1)
        bv.addLayout(g)

        # ---- 단가·금액 (환경설정 show_price='1' 일 때만 보인다) ---------------
        self.price_panel = QFrame()
        self.price_panel.setObjectName("pricePanel")
        ph = QHBoxLayout(self.price_panel)
        ph.setContentsMargins(6, 3, 6, 3)
        ph.setSpacing(5)
        p_lbl1 = QLabel("단가")
        self.unit_price_edit = QLineEdit()
        self.unit_price_edit.setObjectName("priceEdit")
        self.unit_price_edit.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.unit_price_edit.setPlaceholderText("0")
        self.unit_price_edit.setMaximumWidth(96)
        self.unit_price_edit.setToolTip("단가 (원) — 실중량 x 단가로 금액을 계산합니다")
        self.price_unit_label = QLabel("원")
        p_lbl2 = QLabel("금액")
        self.amount_label = QLabel("0 원")
        self.amount_label.setObjectName("amountLabel")
        self.amount_label.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.amount_label.setMinimumWidth(110)
        self.amount_label.setToolTip("금액 = 실중량 x 단가 (환경설정 단가 단위 kg/t 반영)")
        ph.addWidget(p_lbl1)
        ph.addWidget(self.unit_price_edit)
        ph.addWidget(self.price_unit_label)
        ph.addStretch(1)
        ph.addWidget(p_lbl2)
        ph.addWidget(self.amount_label)
        bv.addWidget(self.price_panel)

        # ---- 3단 계량 표시 박스(가로 3칸): 1차(공차)중량 / 2차(영차)중량 / 실중량 ----
        self.first_time_edit = QLineEdit("--:--:--")
        self.first_time_edit.setObjectName("timeSmall")
        self.first_time_edit.setReadOnly(True)
        self.first_time_edit.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.first_time_edit.setMaximumWidth(64)
        self.first_time_edit.setToolTip("1차 계량 시각")

        self.first_weight_edit = QLineEdit("--")
        self.first_weight_edit.setObjectName("weightEdit")
        self.first_weight_edit.setReadOnly(True)
        self.first_weight_edit.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.first_weight_edit.setToolTip("1차(공차) 중량 — [수동]을 켜면 직접 입력할 수 있습니다")
        self.first_unit_label = self._make_unit_label()

        self.second_time_edit = QLineEdit("--:--:--")
        self.second_time_edit.setObjectName("timeSmall")
        self.second_time_edit.setReadOnly(True)
        self.second_time_edit.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.second_time_edit.setMaximumWidth(64)
        self.second_time_edit.setToolTip("2차 계량 시각")

        self.second_weight_edit = QLineEdit("--")
        self.second_weight_edit.setObjectName("weightEdit")
        self.second_weight_edit.setReadOnly(True)
        self.second_weight_edit.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.second_weight_edit.setToolTip("2차(영차) 중량 — [수동]을 켜면 직접 입력할 수 있습니다")
        self.second_unit_label = self._make_unit_label()

        wrow = QHBoxLayout()
        wrow.setContentsMargins(0, 0, 0, 0)
        wrow.setSpacing(5)
        wrow.addWidget(self._build_measure_box(
            "1차(공차)중량", self.first_time_edit, self.first_weight_edit,
            self.first_unit_label, "weightLight"), 1)
        wrow.addWidget(self._build_measure_box(
            "2차(영차)중량", self.second_time_edit, self.second_weight_edit,
            self.second_unit_label, "weightDark"), 1)

        net_box = QFrame()
        net_box.setObjectName("measureBox")
        nv = QVBoxLayout(net_box)
        nv.setContentsMargins(0, 0, 0, 0)
        nv.setSpacing(0)
        net_title = QLabel("실중량")
        net_title.setObjectName("measureTitle")
        nv.addWidget(net_title)
        net_frame = QFrame()
        net_frame.setObjectName("weightNet")
        nf = QHBoxLayout(net_frame)
        nf.setContentsMargins(0, 0, 0, 0)
        nf.setSpacing(0)
        self.net_label = QLabel("-- kg")
        self.net_label.setObjectName("netBox")
        self.net_label.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.net_label.setToolTip("실중량 = |1차 - 2차| - 감량중량")
        nf.addWidget(self.net_label, 1)
        nv.addWidget(net_frame)
        wrow.addWidget(net_box, 1)
        bv.addLayout(wrow)

        self.sel_label = QLabel(
            "선택된 기록 없음 — 분홍색 차량번호·품명·거래처를 입력하고 [1차(F5)] → [계량(F8)]."
        )
        self.sel_label.setObjectName("selLabel")
        self.sel_label.setWordWrap(True)
        bv.addWidget(self.sel_label)

        # ---- 동작 버튼 2줄 --------------------------------------------------
        btns = QGridLayout()
        btns.setContentsMargins(0, 0, 0, 0)
        btns.setHorizontalSpacing(5)
        btns.setVerticalSpacing(5)

        self.first_btn = QPushButton("1차(F5)")
        self.first_btn.setObjectName("firstBtn")
        self.first_btn.setToolTip("1차 계량 모드로 전환 — 차량번호·품명·거래처를 입력한 뒤 [계량(F8)] (F5)")
        self.second_btn = QPushButton("2차(F6)")
        self.second_btn.setObjectName("secondBtn")
        self.second_btn.setToolTip("2차 계량 모드로 전환 — 체류 차량을 클릭한 뒤 [계량(F8)] (F6)")
        self.manual_btn = QPushButton("수동")
        self.manual_btn.setObjectName("manualBtn")
        self.manual_btn.setCheckable(True)
        self.manual_btn.setToolTip(
            "수동 입력(1회계량) — 켜면 1차중량·2차중량을 키보드로 직접 입력해\n"
            "한 번에 계량을 완료합니다. 다시 누르면 CI-200 실시간 중량으로 돌아갑니다."
        )
        self.measure_btn = QPushButton("계량(F8)")
        self.measure_btn.setObjectName("measureBtn")
        self.measure_btn.setToolTip("현재 모드(1차 대기/2차 대기/수동 입력)로 계량을 저장·완료합니다 (F8)")

        self.print_btn = QPushButton("전표 출력")
        self.print_btn.setObjectName("printBtn")
        self.print_btn.setToolTip("선택한 기록의 계량증명서를 인쇄 미리보기로 엽니다 (F3)")
        self.pdf_btn = QPushButton("PDF")
        self.pdf_btn.setObjectName("pdfBtn")
        self.pdf_btn.setToolTip("선택한 기록의 계량증명서를 PDF 파일로 저장합니다")
        self.clear_btn = QPushButton("초기화")
        self.clear_btn.setObjectName("clearBtn")
        self.clear_btn.setToolTip("입력 칸과 선택을 모두 비웁니다")

        btns.addWidget(self.first_btn, 0, 0)
        btns.addWidget(self.second_btn, 0, 1)
        btns.addWidget(self.manual_btn, 0, 2)
        btns.addWidget(self.measure_btn, 0, 3)
        btns.addWidget(self.print_btn, 1, 0)
        btns.addWidget(self.pdf_btn, 1, 1)
        btns.addWidget(self.clear_btn, 1, 2)
        for c in range(4):
            btns.setColumnStretch(c, 1)
        bv.addLayout(btns)
        bv.addStretch(1)
        outer.addWidget(body, 1)
        outer.addStretch(0)

        # 자동완성 모델
        self._comp_vehicle_model = QStringListModel(self)
        self._comp_customer_model = QStringListModel(self)
        self._comp_item_model = QStringListModel(self)
        self._comp_driver_model = QStringListModel(self)
        for edit, model in (
            (self.vehicle_edit, self._comp_vehicle_model),
            (self.customer_edit, self._comp_customer_model),
            (self.item_edit, self._comp_item_model),
            (self.driver_edit, self._comp_driver_model),
        ):
            comp = QCompleter(model, edit)
            comp.setCaseSensitivity(Qt.CaseSensitivity.CaseInsensitive)
            comp.setFilterMode(Qt.MatchFlag.MatchContains)
            comp.setCompletionMode(QCompleter.CompletionMode.PopupCompletion)
            edit.setCompleter(comp)
        return panel

    @staticmethod
    def _make_unit_label() -> QLabel:
        q = QLabel("kg")
        q.setObjectName("unitLabel")
        q.setAlignment(Qt.AlignmentFlag.AlignCenter)
        return q

    @staticmethod
    def _build_measure_box(title: str, time_edit: QLineEdit, weight_edit: QLineEdit,
                           unit_label: QLabel, weight_frame_name: str) -> QFrame:
        box = QFrame()
        box.setObjectName("measureBox")
        v = QVBoxLayout(box)
        v.setContentsMargins(0, 0, 0, 0)
        v.setSpacing(0)
        top = QHBoxLayout()
        top.setContentsMargins(0, 0, 0, 0)
        top.setSpacing(0)
        t = QLabel(title)
        t.setObjectName("measureTitle")
        top.addWidget(t, 1)
        top.addWidget(time_edit, 0)
        v.addLayout(top)
        wf = QFrame()
        wf.setObjectName(weight_frame_name)
        wh = QHBoxLayout(wf)
        wh.setContentsMargins(0, 0, 0, 0)
        wh.setSpacing(0)
        wh.addWidget(weight_edit, 1)
        wh.addWidget(unit_label, 0)
        v.addWidget(wf)
        return box

    # ------------------------------------------------------------------ #
    def _build_done_section(self) -> QFrame:
        """우측 하단 — 「계량완료내역」 헤더(수정·전표 재발행·삭제·기간조회·엑셀) + 표."""
        panel = QFrame()
        panel.setObjectName("donePanel")
        v = QVBoxLayout(panel)
        v.setContentsMargins(0, 0, 0, 0)
        v.setSpacing(0)

        head = QFrame()
        head.setObjectName("doneHeader")
        bar = QHBoxLayout(head)
        bar.setContentsMargins(10, 4, 8, 4)
        bar.setSpacing(4)
        title = QLabel("계량완료내역")
        title.setObjectName("doneHeaderTitle")
        bar.addWidget(title)
        bar.addSpacing(6)

        self.done_edit_btn = QPushButton("수정")
        self.done_edit_btn.setToolTip("선택한 완료 기록의 차량·거래처·품목·감량·중량을 고칩니다")
        self.done_reprint_btn = QPushButton("전표 재발행")
        self.done_reprint_btn.setToolTip("선택한 완료 기록의 계량증명서를 다시 인쇄/미리보기 합니다")
        self.done_delete_btn = QPushButton("삭제")
        self.done_delete_btn.setToolTip("선택한 완료 기록을 삭제합니다 (되돌릴 수 없음)")
        bar.addWidget(self.done_edit_btn)
        bar.addWidget(self.done_reprint_btn)
        bar.addWidget(self.done_delete_btn)
        bar.addStretch(1)

        rl = QLabel("계량 일자")
        self.range_from = QDateEdit(QDate.currentDate())
        self.range_to = QDateEdit(QDate.currentDate())
        for d in (self.range_from, self.range_to):
            d.setCalendarPopup(True)
            d.setDisplayFormat("yyyy-MM-dd")
            d.setMinimumWidth(92)
        self.done_search_btn = QPushButton("기간조회")
        self.done_search_btn.setToolTip("기간으로 완료 내역 다시 조회")
        self.done_excel_btn = QPushButton("엑셀")
        self.done_excel_btn.setToolTip("완료 내역을 엑셀(.xlsx)로 저장")
        bar.addWidget(rl)
        bar.addWidget(self.range_from)
        tilde = QLabel("~")
        bar.addWidget(tilde)
        bar.addWidget(self.range_to)
        bar.addWidget(self.done_search_btn)
        bar.addWidget(self.done_excel_btn)
        v.addWidget(head)

        body = QWidget()
        bv = QVBoxLayout(body)
        bv.setContentsMargins(6, 5, 6, 6)
        bv.setSpacing(4)
        self.done_table = QTableWidget(0, len(DONE_HEADERS))
        self.done_table.setHorizontalHeaderLabels(DONE_HEADERS)
        self._setup_table(self.done_table)
        self.done_table.verticalHeader().setDefaultSectionSize(24)
        self._configure_done_table(self.done_table)
        bv.addWidget(self.done_table, 1)
        v.addWidget(body, 1)
        return panel

    # ------------------------------------------------------------------ #
    def _configure_done_table(self, table: QTableWidget) -> None:
        """완료 내역/보고서 표의 열 구성 — show_price=ON 이면 단가·금액 열을 붙인다."""
        headers = done_headers(self.show_price)
        table.setColumnCount(len(headers))
        table.setHorizontalHeaderLabels(headers)
        hh = table.horizontalHeader()
        for i in range(len(headers)):
            hh.setSectionResizeMode(i, QHeaderView.ResizeMode.ResizeToContents)
        hh.setSectionResizeMode(8, QHeaderView.ResizeMode.Stretch)   # 거래처
        hh.setSectionResizeMode(9, QHeaderView.ResizeMode.Stretch)   # 품목

    # ------------------------------------------------------------------ #
    def _build_report_page(self) -> QWidget:
        """보고서/검색 탭 — 기간·차량·거래처·품목 상세 검색 + 엑셀 + 목록 인쇄."""
        w = QWidget()
        lay = QVBoxLayout(w)
        lay.setContentsMargins(8, 8, 8, 8)
        lay.setSpacing(6)

        flt = QGridLayout()
        flt.setHorizontalSpacing(6)
        flt.setVerticalSpacing(6)

        self.date_from = QDateEdit()
        self.date_to = QDateEdit()
        for d in (self.date_from, self.date_to):
            d.setCalendarPopup(True)
            d.setDisplayFormat("yyyy-MM-dd")
            d.setMinimumWidth(108)
        self.flt_vehicle = QLineEdit()
        self.flt_vehicle.setPlaceholderText("차량번호")
        self.flt_customer = QLineEdit()
        self.flt_customer.setPlaceholderText("거래처")
        self.flt_item = QLineEdit()
        self.flt_item.setPlaceholderText("품목")
        for e in (self.flt_vehicle, self.flt_customer, self.flt_item):
            e.setMinimumWidth(90)

        self.search_btn = QPushButton("검색")
        self.search_btn.setDefault(False)
        self.today_btn = QPushButton("오늘")
        self.month_btn = QPushButton("이번 달")

        flt.addWidget(QLabel("기간"), 0, 0)
        flt.addWidget(self.date_from, 0, 1)
        flt.addWidget(QLabel("~"), 0, 2)
        flt.addWidget(self.date_to, 0, 3)
        flt.addWidget(self.flt_vehicle, 0, 4)
        flt.addWidget(self.flt_customer, 0, 5)
        flt.addWidget(self.flt_item, 0, 6)
        flt.addWidget(self.search_btn, 0, 7)
        flt.addWidget(self.today_btn, 0, 8)
        flt.addWidget(self.month_btn, 0, 9)
        flt.setColumnStretch(4, 1)
        flt.setColumnStretch(5, 1)
        flt.setColumnStretch(6, 1)
        lay.addLayout(flt)

        self.summary_label = QLabel("검색 결과가 없습니다.")
        self.summary_label.setStyleSheet(
            "background:#eef4ff; border:1px solid #c5d4ee; border-radius:6px;"
            "padding:6px 10px; color:#1f3864; font-weight:800; font-size:10.5pt;"
        )
        lay.addWidget(self.summary_label)

        self.report_table = QTableWidget(0, len(DONE_HEADERS))
        self.report_table.setHorizontalHeaderLabels(DONE_HEADERS)
        self._setup_table(self.report_table)
        self._configure_done_table(self.report_table)
        lay.addWidget(self.report_table, 1)

        btns = QHBoxLayout()
        self.export_btn = QPushButton("엑셀 내보내기 (.xlsx)")
        self.done_print_btn = QPushButton("선택 계량표 인쇄 / 미리보기")
        self.list_print_btn = QPushButton("목록 인쇄 (A4)")
        btns.addWidget(self.export_btn)
        btns.addWidget(self.done_print_btn)
        btns.addWidget(self.list_print_btn)
        btns.addStretch(1)
        lay.addLayout(btns)
        return w

    # ------------------------------------------------------------------ #
    def _build_settings_page(self) -> QWidget:
        w = QWidget()
        lay = QVBoxLayout(w)
        lay.setContentsMargins(10, 8, 10, 8)
        lay.setSpacing(8)

        cols = QHBoxLayout()
        cols.setSpacing(10)

        # ---- 왼쪽: 회사 정보 · 인쇄 문구 -------------------------------------
        box_left = QGroupBox("회사 정보 · 인쇄 문구")
        form_left = QFormLayout(box_left)
        form_left.setLabelAlignment(Qt.AlignmentFlag.AlignRight)
        form_left.setHorizontalSpacing(10)
        form_left.setVerticalSpacing(6)

        self.set_company = QLineEdit()
        self.set_bizno = QLineEdit()
        self.set_ceo = QLineEdit()
        self.set_phone = QLineEdit()
        self.set_fax = QLineEdit()
        self.set_address = QLineEdit()
        self.set_ticket_note = QLineEdit()

        form_left.addRow("회사명", self.set_company)
        form_left.addRow("사업자번호", self.set_bizno)
        form_left.addRow("대표자", self.set_ceo)
        form_left.addRow("전화번호 (TEL)", self.set_phone)
        form_left.addRow("팩스번호 (FAX)", self.set_fax)
        form_left.addRow("주소", self.set_address)
        form_left.addRow("계량증명서 안내문구", self.set_ticket_note)
        cols.addWidget(box_left, 1)

        # ---- 오른쪽: 계량 단위 · 장비 · 인쇄 · 표시 ---------------------------
        box_right = QGroupBox("계량 단위 · 장비 · 인쇄 양식 · 표시 설정")
        form_right = QFormLayout(box_right)
        form_right.setLabelAlignment(Qt.AlignmentFlag.AlignRight)
        form_right.setHorizontalSpacing(10)
        form_right.setVerticalSpacing(6)

        self.set_unit = QComboBox()
        self.set_unit.addItem("kg", "kg")
        self.set_unit.addItem("t (톤)", "t")
        self.set_price_unit = QComboBox()
        self.set_price_unit.addItem("kg 당 (원/kg)", "kg")
        self.set_price_unit.addItem("t(톤) 당 (원/t)", "t")
        self.set_port = QComboBox()
        self.set_port.setEditable(True)
        self.set_baud = QComboBox()
        for code in sorted(BAUDRATE_TABLE):
            b = BAUDRATE_TABLE[code]
            self.set_baud.addItem(f"{b} bps", b)
        self.set_print_format = QComboBox()
        self.set_print_format.addItem("A4 3연식(가로) — 기본", "A4_3")
        self.set_print_format.addItem("80mm 영수증 양식", "80mm")
        self.set_print_format.addItem("A4 1매 (세로)", "A4")
        self.set_prefix = QLineEdit()

        self.set_show_price = QCheckBox("단가·금액 표시 (화면·계량증명서·엑셀)")
        self.set_show_price.setToolTip(
            "켜면 메인 화면 입력 폼·완료 내역·보고서 표·계량증명서·엑셀에 단가와 금액이 표시됩니다.\n"
            "기본은 꺼짐(숨김)입니다."
        )
        self.set_auto_print = QCheckBox("계량 완료 시 계량증명서 자동 출력")
        self.set_auto_print.setToolTip(
            "켜면 2차 계량/1회계량 완료 직후 기본 프린터로 계량증명서를 바로 인쇄합니다."
        )

        form_right.addRow("기본 계량 단위", self.set_unit)
        form_right.addRow("단가 단위", self.set_price_unit)
        form_right.addRow("COM 포트", self.set_port)
        form_right.addRow("보드레이트", self.set_baud)
        form_right.addRow("인쇄 양식", self.set_print_format)
        form_right.addRow("계량번호 접두어", self.set_prefix)
        form_right.addRow("", self.set_show_price)
        form_right.addRow("", self.set_auto_print)
        cols.addWidget(box_right, 1)
        lay.addLayout(cols)

        row = QHBoxLayout()
        self.settings_save_btn = QPushButton("설정 저장")
        self.settings_save_btn.setObjectName("primaryBtn")
        self.settings_reload_btn = QPushButton("되돌리기")
        row.addWidget(self.settings_save_btn)
        row.addWidget(self.settings_reload_btn)
        row.addStretch(1)
        lay.addLayout(row)

        self.db_path_label = QLabel(
            f"데이터베이스 파일: {os.path.abspath(self.db.path)}\n"
            "이 파일 하나에 모든 계량 기록과 설정이 저장됩니다. 백업은 이 파일을 복사하면 됩니다."
        )
        self.db_path_label.setStyleSheet("color:#667085; font-size:9pt;")
        lay.addWidget(self.db_path_label)
        lay.addStretch(1)

        self.set_port.setMinimumWidth(140)
        return w

    # ------------------------------------------------------------------ #
    @staticmethod
    def _setup_table(table: QTableWidget) -> None:
        table.verticalHeader().setVisible(False)
        table.setEditTriggers(QAbstractItemView.EditTrigger.NoEditTriggers)
        table.setSelectionBehavior(QAbstractItemView.SelectionBehavior.SelectRows)
        table.setSelectionMode(QAbstractItemView.SelectionMode.SingleSelection)
        table.setAlternatingRowColors(True)
        table.setSortingEnabled(False)
        table.verticalHeader().setDefaultSectionSize(24)

    # ================================================================== #
    # 단축키 — F5(1차) · F6(2차) · F8(계량) · F3(전표 출력)
    # ================================================================== #
    def _install_shortcuts(self) -> None:
        self._shortcuts = []
        mapping = (
            ("shortcut_first", Qt.Key.Key_F5, self._on_first_mode),
            ("shortcut_second", Qt.Key.Key_F6, self._on_second_mode),
            ("shortcut_measure", Qt.Key.Key_F8, self._on_measure),
            ("shortcut_print", Qt.Key.Key_F3, self._on_print_ticket),
        )
        for attr, key, slot in mapping:
            sc = QShortcut(QKeySequence(key), self)
            sc.setContext(Qt.ShortcutContext.WindowShortcut)
            sc.activated.connect(slot)
            setattr(self, attr, sc)
            self._shortcuts.append(sc)

    # ================================================================== #
    # 시그널 연결
    # ================================================================== #
    def _wire_signals(self) -> None:
        # 통신/시뮬레이터 바
        self.comm.refresh_ports_btn.clicked.connect(self._on_refresh_ports_clicked)
        self.comm.connect_btn.toggled.connect(self._on_connect_toggled)
        self.comm.sim_btn.toggled.connect(self._on_sim_toggled)
        self.comm.sim_enter_btn.clicked.connect(self._on_sim_enter)
        self.comm.sim_zero_btn.clicked.connect(self._on_sim_zero)
        self.comm.sim_overload_btn.toggled.connect(self._on_sim_overload)
        self.comm.sim_unstable_btn.toggled.connect(self._on_sim_unstable)

        # 좌측 동작 버튼 (1차(F5) / 2차(F6) / 수동 / 계량(F8) / 전표 출력 / PDF / 초기화)
        self.first_btn.clicked.connect(self._on_first_mode)
        self.second_btn.clicked.connect(self._on_second_mode)
        self.manual_btn.toggled.connect(self._on_manual_toggled)
        self.measure_btn.clicked.connect(self._on_measure)
        self.print_btn.clicked.connect(self._on_print_ticket)
        self.pdf_btn.clicked.connect(self._on_save_pdf)
        self.clear_btn.clicked.connect(self._clear_form)
        self.print_format_combo.currentIndexChanged.connect(self._on_print_format_changed)

        # 감량·수기 중량·단가 입력 즉시 미리 계산
        self.loss_pct_edit.textChanged.connect(lambda _t: self._recalc_preview())
        self.first_weight_edit.textChanged.connect(lambda _t: self._recalc_preview())
        self.second_weight_edit.textChanged.connect(lambda _t: self._recalc_preview())
        self.unit_price_edit.textChanged.connect(lambda _t: self._recalc_preview())

        # 탭
        self.tab_bar.currentChanged.connect(self._on_tab_changed)

        # 체류차량 (좌측 상단)
        self.waiting_table.cellClicked.connect(self._on_waiting_clicked)
        self.waiting_edit_btn.clicked.connect(self._on_edit_waiting)
        self.waiting_delete_btn.clicked.connect(self._on_cancel_waiting)
        self.waiting_refresh_btn.clicked.connect(self._on_refresh_main)

        # 계량완료내역 (우측 하단)
        self.done_table.cellClicked.connect(self._on_done_clicked)
        self.done_search_btn.clicked.connect(self._on_done_search_clicked)
        self.done_excel_btn.clicked.connect(self._on_done_excel)
        self.done_edit_btn.clicked.connect(self._on_edit_done)
        self.done_delete_btn.clicked.connect(self._on_delete_done)
        self.done_reprint_btn.clicked.connect(self._on_reprint_done)

        # 보고서/검색 탭
        self.search_btn.clicked.connect(lambda: self._on_report_search())
        self.today_btn.clicked.connect(self._on_today_clicked)
        self.month_btn.clicked.connect(self._on_month_clicked)
        self.report_table.cellClicked.connect(self._on_report_clicked)
        self.export_btn.clicked.connect(self._on_export_excel)
        self.done_print_btn.clicked.connect(self._on_print_selected_done)
        self.list_print_btn.clicked.connect(self._on_print_list)
        for e in (self.flt_vehicle, self.flt_customer, self.flt_item):
            e.returnPressed.connect(lambda: self._on_report_search())

        # 환경설정
        self.settings_save_btn.clicked.connect(self._on_save_settings)
        self.settings_reload_btn.clicked.connect(self._load_settings_into_form)

    # ================================================================== #
    # 단축키 (keyPressEvent 는 QShortcut 이 안 받을 때의 대비)
    # ================================================================== #
    def keyPressEvent(self, event):  # noqa: N802 (Qt 이름)
        if event.key() == Qt.Key.Key_F5:
            self._on_first_mode()
            return
        if event.key() == Qt.Key.Key_F6:
            self._on_second_mode()
            return
        if event.key() == Qt.Key.Key_F8:
            self._on_measure()
            return
        if event.key() == Qt.Key.Key_F3:
            self._on_print_ticket()
            return
        super().keyPressEvent(event)

    # ================================================================== #
    # 탭 전환
    # ================================================================== #
    def _on_tab_changed(self, index: int) -> None:
        if not hasattr(self, "stack"):
            return
        self.stack.setCurrentIndex(index)
        if index == TAB_MAIN:
            self.refresh_waiting()
            self.refresh_done()
            self._sync_form()
        elif index == TAB_REPORT:
            self._on_report_search(silent=True)
        elif index == TAB_SETTINGS:
            self._load_settings_into_form()

    # ================================================================== #
    # 모드 (1차 대기 / 2차 대기 / 수동 입력)
    # ================================================================== #
    def _set_mode(self, mode: str) -> None:
        if mode not in (MODE_FIRST, MODE_SECOND, MODE_MANUAL):
            mode = MODE_FIRST
        self.mode = mode
        if hasattr(self, "mode_label"):
            self.mode_label.setText(f"● {MODE_TEXT.get(mode, mode)}")
            self.mode_label.setProperty("mode", mode)
            self.mode_label.style().unpolish(self.mode_label)
            self.mode_label.style().polish(self.mode_label)
        for btn, key in (
            (getattr(self, "first_btn", None), MODE_FIRST),
            (getattr(self, "second_btn", None), MODE_SECOND),
            (getattr(self, "manual_btn", None), MODE_MANUAL),
        ):
            if btn is None:
                continue
            btn.setProperty("active", "true" if key == mode else "false")
            btn.style().unpolish(btn)
            btn.style().polish(btn)

    def _mode_after_complete(self) -> str:
        """완료 직후 모드 — 수동이 켜져 있으면 수동 입력, 아니면 1차 대기."""
        return MODE_MANUAL if self.manual_btn.isChecked() else MODE_FIRST

    def _on_first_mode(self) -> None:
        """[1차(F5)] — 1차 계량 모드. 폼을 비우고 분홍색 필수 칸부터 채우게 한다."""
        self._clear_form(silent=True)
        self._set_mode(MODE_FIRST)
        self.vehicle_edit.setFocus()
        self.vehicle_edit.selectAll()
        self.statusBar().showMessage(
            "1차 대기 — 분홍색 차량번호·품명·거래처를 입력하고 [계량(F8)]을 누르세요.", 6000,
        )

    def _on_second_mode(self) -> None:
        """[2차(F6)] — 체류 차량을 2차 계량 대상으로 잡고 2차 대기 모드로 바꾼다."""
        rec = self._find_target_waiting()
        if rec is None:
            self._set_mode(MODE_SECOND)
            if not self.db.get_waiting():
                QMessageBox.information(
                    self, "2차 계량",
                    "1차 계량을 마친 체류 차량이 없습니다.\n"
                    "먼저 [1차(F5)] → [계량(F8)]로 1차 계량을 저장하세요.",
                )
            else:
                QMessageBox.information(
                    self, "2차 계량",
                    "좌측 상단 [1차계량 완료 (체류)] 목록에서 2차 계량할 차량을 먼저 클릭하세요.",
                )
                self.waiting_table.setFocus()
            return
        same = (
            self._current_record is not None
            and self._current_record.get("id") == rec.get("id")
            and self._current_record.get("status") == STATUS_WAITING
        )
        self._selected_waiting_id = int(rec["id"])
        self._current_record = rec
        if not same:
            # 이미 이 체류차량을 클릭해 폼에 채워 둔 상태면 입력값(감량% 등)을 덮어쓰지 않는다
            self._fill_form_from_record(rec)
        self._set_mode(MODE_SECOND)
        self._sync_form()
        self.statusBar().showMessage(
            f"2차 대기 — {rec['weigh_no']} · {rec['vehicle_no']} · "
            f"1차 {_fmt_weight_trim(rec['first_weight'])} {rec['unit']} — 중량이 안정되면 [계량(F8)]", 6000,
        )

    def _on_measure(self) -> None:
        """[계량(F8)] — 현재 모드에 맞게 1차 저장 / 2차 완료 / 수동 1회계량 완료."""
        if self.mode == MODE_MANUAL:
            self._do_manual_complete()
        elif self.mode == MODE_SECOND:
            self._do_complete_second()
        else:
            self._do_save_first()

    # ================================================================== #
    # 연결 / 시뮬레이터
    # ================================================================== #
    def _push(self, kind: str, payload) -> None:
        try:
            self._queue.put_nowait((kind, payload))
        except queue.Full:
            try:
                self._queue.get_nowait()
                self._queue.put_nowait((kind, payload))
            except queue.Empty:
                pass

    def _push_frame(self, frame: CI200Frame) -> None:
        self._push("frame", frame)

    def _push_status(self, state: str, message: str) -> None:
        self._push("status", (state, message))

    def _refresh_ports(self, initial: bool = False) -> None:
        saved_port = self.db.get_setting("com_port") or "COM1"
        self.comm.refresh_ports(saved_port)
        cur = self.set_port.currentText().strip() or saved_port
        self.set_port.blockSignals(True)
        self.set_port.clear()
        self.set_port.addItems([
            self.comm.port_combo.itemText(i) for i in range(self.comm.port_combo.count())
        ])
        if cur and self.set_port.findText(cur) == -1:
            self.set_port.addItem(cur)
        self.set_port.setCurrentText(cur)
        self.set_port.blockSignals(False)

        saved_baud = self.db.get_int_setting("baudrate", 9600)
        idx = self.comm.baud_combo.findData(saved_baud)
        if idx >= 0:
            self.comm.baud_combo.setCurrentIndex(idx)

    def _on_refresh_ports_clicked(self) -> None:
        self._refresh_ports()
        self.statusBar().showMessage("시리얼 포트 목록을 다시 읽었습니다.", 3000)

    # ---- 시리얼 ----------------------------------------------------------
    def _start_serial(self, port: str, baud: int) -> None:
        self._stop_serial(keep_button_state=True)
        self.lamps.reset()
        self.db.set_setting("com_port", port)
        self.db.set_setting("baudrate", str(baud))
        self._reader = SerialReader(
            port=port, baudrate=baud,
            on_frame=self._push_frame, on_status=self._push_status,
        )
        self._reader.start()
        self.comm.set_connection_status(f"{port} 연결 중...", "#ef6c00")
        self.statusBar().showMessage(f"{port} ({baud}bps) 연결 시도 중...")

    def _stop_serial(self, keep_button_state: bool = False) -> None:
        if self._reader is not None:
            try:
                self._reader.stop()
            except Exception:
                pass
            self._reader = None
        if not keep_button_state:
            self.comm.connect_btn.blockSignals(True)
            self.comm.connect_btn.setChecked(False)
            self.comm.connect_btn.blockSignals(False)
        self._last_frame = None
        self.banner.show_no_frame()
        self.lamps.show_no_frame()
        self.lamps.set_connection(False)
        self._set_conn_badge(False)
        self.comm.set_connection_status("연결 안 됨", "#667085")
        self._sync_form()

    def _on_connect_toggled(self, checked: bool) -> None:
        if checked:
            if self.comm.sim_btn.isChecked():
                self._stop_simulator()
            port = self.comm.port_combo.currentText().strip()
            if not port:
                QMessageBox.warning(self, "COM 포트", "COM 포트를 선택하세요. (예: COM1, COM3)")
                self.comm.connect_btn.blockSignals(True)
                self.comm.connect_btn.setChecked(False)
                self.comm.connect_btn.blockSignals(False)
                return
            baud = int(self.comm.baud_combo.currentData() or 9600)
            self._start_serial(port, baud)
        else:
            self._stop_serial()
            self.statusBar().showMessage("시리얼 연결을 해제했습니다.", 3000)

    # ---- 시뮬레이터 ------------------------------------------------------
    def _start_simulator(self) -> None:
        self._stop_simulator(update_button=False)
        self.lamps.reset()
        self._sim = Simulator(
            on_frame=self._push_frame, on_status=self._push_status,
            device_id=0, unit="kg",
        )
        self._sim.start()
        self.comm.sim_bar.setEnabled(True)
        self.comm.sim_bar.setVisible(True)          # 시뮬레이터 켜졌을 때만 표시
        self._reset_sim_buttons()
        self.statusBar().showMessage("시뮬레이터 시작 — 목표 중량을 정하고 [차량 진입]을 누르세요.")

    def _reset_sim_buttons(self) -> None:
        for b in (self.comm.sim_overload_btn, self.comm.sim_unstable_btn):
            b.blockSignals(True)
            b.setChecked(False)
            b.blockSignals(False)

    def _stop_simulator(self, update_button: bool = True) -> None:
        if self._sim is not None:
            try:
                self._sim.stop()
            except Exception:
                pass
            self._sim = None
        if update_button:
            self.comm.sim_btn.blockSignals(True)
            self.comm.sim_btn.setChecked(False)
            self.comm.sim_btn.blockSignals(False)
        self.comm.sim_bar.setEnabled(False)
        self.comm.sim_bar.setVisible(False)
        self._reset_sim_buttons()
        self._last_frame = None
        self.banner.show_no_frame()
        self.lamps.show_no_frame()
        self.lamps.set_connection(False)
        self._set_conn_badge(False)
        self.comm.set_connection_status("연결 안 됨", "#667085")
        self._sync_form()

    def _on_sim_toggled(self, checked: bool) -> None:
        if checked:
            if self.comm.connect_btn.isChecked():
                self._stop_serial()
            self._start_simulator()
        else:
            self._stop_simulator()
            self.statusBar().showMessage("시뮬레이터를 중지했습니다.", 3000)

    def _sim_target_kg(self) -> Optional[float]:
        v = _parse_number(self.comm.sim_target_combo.currentText())
        if v is None or v < 0:
            QMessageBox.warning(self, "목표 중량", "목표 중량(kg)을 숫자로 입력하세요.")
            return None
        return v

    def _on_sim_enter(self) -> None:
        if self._sim is None:
            return
        target = self._sim_target_kg()
        if target is None:
            return
        self._reset_sim_buttons()
        self._sim.set_status(None)
        self._sim.truck_enter(target)
        self.statusBar().showMessage(f"시뮬레이터: 차량 진입 — 목표 {target:,.0f} kg 로 상승 중...")

    def _on_sim_zero(self) -> None:
        if self._sim is None:
            return
        self._reset_sim_buttons()
        self._sim.set_status(None)
        self._sim.zero()
        self.statusBar().showMessage("시뮬레이터: 영점으로 복귀")

    def _on_sim_overload(self, checked: bool) -> None:
        if self._sim is None:
            return
        if checked:
            self.comm.sim_unstable_btn.blockSignals(True)
            self.comm.sim_unstable_btn.setChecked(False)
            self.comm.sim_unstable_btn.blockSignals(False)
            self._sim.set_status("OL")
        elif not self.comm.sim_unstable_btn.isChecked():
            self._sim.set_status(None)

    def _on_sim_unstable(self, checked: bool) -> None:
        if self._sim is None:
            return
        if checked:
            self.comm.sim_overload_btn.blockSignals(True)
            self.comm.sim_overload_btn.setChecked(False)
            self.comm.sim_overload_btn.blockSignals(False)
            self._sim.set_status("US")
        elif not self.comm.sim_overload_btn.isChecked():
            self._sim.set_status(None)

    # ------------------------------------------------------------------ #
    # 수신 이벤트 처리 (GUI 스레드)
    # ------------------------------------------------------------------ #
    def _on_tick(self) -> None:
        latest: Optional[CI200Frame] = None
        for _ in range(40):
            try:
                kind, payload = self._queue.get_nowait()
            except queue.Empty:
                break
            if kind == "frame":
                latest = payload
            elif kind == "status":
                self._handle_status_event(payload[0], payload[1])
        if latest is not None:
            self._apply_frame(latest)

    def _apply_frame(self, frame: CI200Frame) -> None:
        self._last_frame = frame
        self.banner.update_frame(frame)
        self.lamps.update_frame(frame)
        self.lamps.pulse()
        self._sync_form()

    def _handle_status_event(self, state: str, message: str) -> None:
        colors = {
            "connected": "#2e7d32",
            "connecting": "#ef6c00",
            "reconnecting": "#ef6c00",
            "error": "#c62828",
            "disconnected": "#667085",
        }
        self.comm.set_connection_status(message or state, colors.get(state, "#667085"))
        connected = state == "connected"
        self._set_conn_badge(connected)
        self.lamps.set_connection(connected)
        if state in ("error", "disconnected", "reconnecting"):
            self._last_frame = None
            self.banner.show_no_frame()
            self.lamps.show_no_frame()
            self._sync_form()
        if message:
            self.statusBar().showMessage(message, 6000)

    # ================================================================== #
    # 폼 상태 · 미리보기
    # ================================================================== #
    def _live_weight(self) -> Optional[float]:
        f = self._last_frame
        if f is None or f.status == "OL" or f.weight is None:
            return None
        return float(f.weight)

    def _live_unit(self) -> str:
        f = self._last_frame
        if f is not None and f.unit:
            return f.unit
        return self.db.get_setting("unit") or "kg"

    def _refresh_current_record(self) -> Optional[Dict[str, Any]]:
        """선택된 기록을 DB 최신값으로 다시 읽는다 (삭제됐으면 선택 해제)."""
        rec = self._current_record
        if rec is None:
            return None
        rid = rec.get("id")
        fresh = self.db.get(int(rid)) if rid is not None else None
        if fresh is None:
            self._current_record = None
            if self._selected_waiting_id == rid:
                self._selected_waiting_id = None
            return None
        self._current_record = fresh
        return fresh

    def _loss_pct_value(self) -> Optional[float]:
        raw = (self.loss_pct_edit.text() or "").strip().replace("%", "").replace(",", "").replace(" ", "")
        if raw == "":
            return 0.0
        try:
            v = float(raw)
        except ValueError:
            return None
        if v < 0:
            v = 0.0
        if v > 100:
            v = 100.0
        return v

    def _current_unit_price(self) -> float:
        """입력 칸의 단가 — show_price 가 꺼져 있으면 항상 0."""
        if not getattr(self, "show_price", False):
            return 0.0
        raw = (self.unit_price_edit.text() or "").strip().replace(",", "")
        if raw == "":
            return 0.0
        try:
            v = float(raw)
        except ValueError:
            return 0.0
        return max(0.0, v)

    def _calc_amount_preview(self, net: float) -> int:
        unit = self.db.get_setting("unit") or "kg"
        price_unit = self.db.get_setting("price_unit") or unit
        return Database._calc_amount(net, unit, price_unit, self._current_unit_price())

    def _recalc_preview(self) -> None:
        """입력 칸의 1차/2차 중량과 감량(%)으로 감량중량·실중량(·금액)을 미리 계산한다."""
        w1 = _parse_number(self.first_weight_edit.text())
        w2_raw = (self.second_weight_edit.text() or "").strip()
        if w2_raw == "1회":
            w2 = 0.0
        else:
            w2 = _parse_number(w2_raw)
            if w2 is None and self.manual_btn.isChecked():
                # 수동 모드에서 2차 칸이 비어 있으면 0(공차)으로 본다 (1회 단발과 같은 계산)
                w2 = 0.0
        pct = self._loss_pct_value()
        if pct is None:
            pct = 0.0
        if w1 is None or w2 is None or w1 < 0 or w2 < 0:
            self.loss_weight_label.setText("0 kg")
            self.net_label.setText("-- kg")
            if hasattr(self, "amount_label"):
                self.amount_label.setText("0 원")
            return
        base = calc_net_weight(w1, w2)
        loss = calc_loss_weight(base, pct)
        net = max(0.0, base - loss)
        self.loss_weight_label.setText(f"{_fmt_weight_trim(loss)} kg")
        self.net_label.setText(f"{_fmt_weight_trim(net)} kg")
        if hasattr(self, "amount_label"):
            if self.show_price:
                amount = self._calc_amount_preview(net)
                self.amount_label.setText(f"{amount:,} 원")
            else:
                self.amount_label.setText("0 원")

    def _sync_form(self) -> None:
        """수신 프레임·선택 기록 변화에 맞춰 읽기전용 실시간 칸들을 갱신한다.

        사용자가 입력하는 칸(차량·품목·거래처·기사·비고·감량·수기 중량)은 건드리지 않는다.
        """
        rec = self._refresh_current_record()
        manual = self.manual_btn.isChecked()
        live = self._live_weight()
        default_unit = self.db.get_setting("unit") or "kg"
        unit = (rec.get("unit") if rec else None) or (self._live_unit() if live is not None else default_unit)

        if rec is None or rec.get("status") == STATUS_WAITING:
            if not manual:
                if rec is None:
                    if live is not None:
                        self.first_weight_edit.setText(_fmt_weight_trim(live))
                        self.first_time_edit.setText(datetime.now().strftime("%H:%M:%S"))
                    else:
                        self.first_weight_edit.setText("--")
                        self.first_time_edit.setText("--:--:--")
                else:
                    self.first_weight_edit.setText(_fmt_weight_trim(rec.get("first_weight")))
                    self.first_time_edit.setText(_hms(rec.get("first_time")))
                if live is not None:
                    self.second_weight_edit.setText(_fmt_weight_trim(live))
                    self.second_time_edit.setText(datetime.now().strftime("%H:%M:%S"))
                else:
                    self.second_weight_edit.setText("--")
                    self.second_time_edit.setText("--:--:--")

        self.first_unit_label.setText(unit)
        self.second_unit_label.setText(unit)
        self._recalc_preview()

    def _fill_form_from_record(self, rec: Dict[str, Any]) -> None:
        """선택한 기록의 모든 값을 왼쪽 「차량정보」 입력 칸에 채운다."""
        src_time = rec.get("first_time") or rec.get("created_at") or ""
        try:
            dt = datetime.strptime(str(src_time)[:19], "%Y-%m-%d %H:%M:%S")
            self.date_edit.setDate(QDate(dt.year, dt.month, dt.day))
        except ValueError:
            pass
        self.vehicle_edit.setText(rec.get("vehicle_no") or "")
        self.customer_edit.setText(rec.get("customer") or "")
        self.item_edit.setText(rec.get("item") or "")
        self.driver_edit.setText(rec.get("driver") or "")
        self.note_edit.setText(rec.get("note") or "")
        self.first_time_edit.setText(_hms(rec.get("first_time")))
        fw = rec.get("first_weight")
        self.first_weight_edit.setText(_fmt_weight_trim(fw) if fw is not None else "--")
        self.second_time_edit.setText(_hms(rec.get("second_time")) if rec.get("second_time") else "--:--:--")
        if rec.get("status") == STATUS_DONE:
            if rec.get("single_shot"):
                self.second_weight_edit.setText("1회")
            elif rec.get("second_weight") is not None:
                self.second_weight_edit.setText(_fmt_weight_trim(rec.get("second_weight")))
            else:
                self.second_weight_edit.setText("--")
        else:
            self.second_weight_edit.setText("--")
        self.loss_pct_edit.setText(_fmt_pct(rec.get("loss_pct") or 0))
        up = rec.get("unit_price") or 0
        self.unit_price_edit.setText(_fmt_weight_trim(up) if up else "")
        self._update_sel_label(rec)

    def _form_fields(self) -> Dict[str, str]:
        return {
            "vehicle_no": self.vehicle_edit.text().strip(),
            "customer": self.customer_edit.text().strip(),
            "item": self.item_edit.text().strip(),
            "driver": self.driver_edit.text().strip(),
            "site": "",
            "note": self.note_edit.text().strip(),
        }

    def _form_datetime(self) -> datetime:
        d = self.date_edit.date()
        now = datetime.now()
        return datetime(d.year(), d.month(), d.day(), now.hour, now.minute, now.second)

    def _update_sel_label(self, rec: Optional[Dict[str, Any]]) -> None:
        if rec is None:
            self.sel_label.setText(
                "선택된 기록 없음 — 분홍색 차량번호·품명·거래처를 입력하고 [1차(F5)] → [계량(F8)]."
            )
        elif rec.get("status") == STATUS_WAITING:
            self.sel_label.setText(
                f"▣ 2차 계량 대상: {rec['weigh_no']} · {rec['vehicle_no']} · "
                f"1차 {_fmt_weight_trim(rec['first_weight'])} {rec['unit']} ({_hms(rec['first_time'])}) — [계량(F8)]"
            )
        else:
            self.sel_label.setText(
                f"▣ 완료 기록: {rec['weigh_no']} · {rec['vehicle_no']} · "
                f"실중량 {_fmt_weight_trim(rec.get('net_weight'))} {rec['unit']}"
            )

    # ------------------------------------------------------------------ #
    def _on_manual_toggled(self, checked: bool) -> None:
        for e in (self.first_weight_edit, self.second_weight_edit):
            e.setReadOnly(not checked)
            e.setProperty("manual", "true" if checked else "false")
            e.style().unpolish(e)
            e.style().polish(e)
        if checked:
            self._set_mode(MODE_MANUAL)
            self.statusBar().showMessage(
                "수동 입력 — 차량번호·품명·거래처와 1차중량·2차중량을 입력하고 [계량(F8)]을 누르세요.", 6000,
            )
        else:
            self._set_mode(MODE_FIRST)
            self.statusBar().showMessage("수동 입력 OFF — CI-200 실시간 중량을 사용합니다.", 4000)
        self._sync_form()

    def _clear_form(self, silent: bool = False) -> None:
        for e in (self.vehicle_edit, self.customer_edit, self.item_edit,
                  self.driver_edit, self.note_edit, self.unit_price_edit):
            e.clear()
        self.date_edit.setDate(QDate.currentDate())
        self.loss_pct_edit.setText("0")
        self.first_time_edit.setText("--:--:--")
        self.second_time_edit.setText("--:--:--")
        self.first_weight_edit.setText("--")
        self.second_weight_edit.setText("--")
        self.loss_weight_label.setText("0 kg")
        self.net_label.setText("-- kg")
        self.amount_label.setText("0 원")
        self._selected_waiting_id = None
        self._current_record = None
        self.waiting_table.clearSelection()
        self.done_table.clearSelection()
        self.report_table.clearSelection()
        self._update_sel_label(None)
        self._sync_form()
        self.vehicle_edit.setFocus()
        if not silent:
            self.statusBar().showMessage("화면을 청소했습니다. (입력 초기화)", 3000)

    def _refresh_completers(self) -> None:
        for model, values in (
            (self._comp_vehicle_model, self.db.autocomplete_vehicle()),
            (self._comp_customer_model, self.db.autocomplete_customer()),
            (self._comp_item_model, self.db.autocomplete_item()),
            (self._comp_driver_model, self.db.autocomplete_driver()),
        ):
            model.setStringList(values)

    # ================================================================== #
    # 중량 소스 (CI-200 ST 프레임 또는 수동 입력)
    # ================================================================== #
    def _stable_frame_or_warn(self) -> Optional[CI200Frame]:
        f = self._last_frame
        if f is None:
            QMessageBox.warning(
                self, "중량 없음",
                "현재 저울 중량이 없습니다.\n\n"
                "· 실제 CI-200 이면 COM 포트를 연결하세요.\n"
                "· 시험 중이면 [시뮬레이터]를 켜고 [차량 진입]을 누르세요.\n"
                "· 저울 없이 입력하려면 [수동]을 켜고 중량을 직접 입력하세요.",
            )
            return None
        if f.status == "OL" or f.weight is None:
            QMessageBox.warning(self, "과부하 (OL)", "과부하(OL) 상태에서는 계량할 수 없습니다. 차량/화물을 내린 뒤 다시 시도하세요.")
            return None
        if f.status != "ST":
            QMessageBox.warning(
                self, "중량 불안정 (US)",
                "중량이 아직 안정(ST)되지 않았습니다.\n화면의 상태 상자가 초록(중량안정)이 된 뒤 계량하세요.",
            )
            return None
        return f

    def _source_weight(self, which: str) -> Optional[tuple]:
        """계량할 중량과 단위 — 수동이면 입력 칸, 아니면 CI-200 ST 프레임."""
        if self.manual_btn.isChecked():
            edit = self.first_weight_edit if which == "first" else self.second_weight_edit
            raw = (edit.text() or "").strip()
            v = _parse_number(raw)
            if raw in ("", "--", "1회") or v is None or v < 0:
                QMessageBox.warning(
                    self, "수동 중량 입력",
                    f"{'1차' if which == 'first' else '2차'} 중량 칸에 0 이상의 숫자를 입력하세요.\n"
                    "(수동 입력 모드가 켜져 있습니다)",
                )
                edit.setFocus()
                edit.selectAll()
                return None
            rec = self._current_record
            unit = (rec.get("unit") if rec and rec.get("unit") else None) \
                or self.db.get_setting("unit") or "kg"
            return float(v), unit
        frame = self._stable_frame_or_warn()
        if frame is None:
            return None
        return float(frame.weight), (frame.unit or self.db.get_setting("unit") or "kg")

    def _require_pink_fields(self) -> bool:
        """분홍색 필수 칸(차량번호·품명·거래처)이 모두 채워졌는지 확인한다."""
        checks = (
            ("차량번호", self.vehicle_edit),
            ("품명", self.item_edit),
            ("거래처", self.customer_edit),
        )
        for name, widget in checks:
            if not widget.text().strip():
                QMessageBox.warning(self, name, f"{name}을(를) 입력하세요. (분홍색 필수 칸)")
                widget.setFocus()
                widget.selectAll()
                return False
        return True

    # ================================================================== #
    # 계량 처리 — 1차 저장 / 2차 완료 / 수동 1회계량
    # ================================================================== #
    def _do_save_first(self) -> None:
        """1차(공차) 계량 저장 — 차량번호·품명·거래처(분홍색) 필수."""
        if not self._require_pink_fields():
            return
        src = self._source_weight("first")
        if src is None:
            return
        weight, unit = src
        fields = self._form_fields()
        pct = self._loss_pct_value()
        if pct is None:
            QMessageBox.warning(self, "감량 (%)", "감량은 0~100 사이 숫자로 입력하세요.")
            self.loss_pct_edit.setFocus()
            return

        # 같은 차량이 이미 미출차 대기 중이면 2차 계량으로 전환할지 묻는다
        existing = self.db.find_waiting_by_vehicle(fields["vehicle_no"])
        if existing is not None:
            ans = QMessageBox.question(
                self, "미출차 기록 있음",
                f"차량 {fields['vehicle_no']} 의 미출차 기록이 이미 있습니다.\n\n"
                f"계량번호: {existing['weigh_no']}\n"
                f"1차 중량: {_fmt_compact(existing['first_weight'])} {existing['unit']} "
                f"({existing['first_time']})\n\n"
                "예(Y): 이 차량의 2차 계량으로 전환  /  아니오(N): 새로 1차 계량 저장",
                QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
                QMessageBox.StandardButton.Yes,
            )
            if ans == QMessageBox.StandardButton.Yes:
                self._selected_waiting_id = int(existing["id"])
                self._current_record = existing
                self._fill_form_from_record(existing)
                self._set_mode(MODE_SECOND)
                self._sync_form()
                self.statusBar().showMessage(
                    f"2차 대기로 전환 — {existing['weigh_no']} · {existing['vehicle_no']} · [계량(F8)]", 5000,
                )
                return

        rid = self.db.save_first_weighing(
            fields["vehicle_no"], float(weight),
            customer=fields["customer"], item=fields["item"],
            driver=fields["driver"], site=fields["site"], note=fields["note"],
            loss_pct=pct, unit_price=self._current_unit_price(),
            unit=unit, when=self._form_datetime(),
        )
        rec = self.db.get(rid)
        self._selected_waiting_id = rid
        self._current_record = rec
        self._fill_form_from_record(rec)
        self._set_mode(MODE_SECOND)
        self.refresh_waiting()
        self.refresh_done()
        self._refresh_completers()
        self._sync_form()
        self.statusBar().showMessage(
            f"1차 계량 저장: {rec['weigh_no']} · {rec['vehicle_no']} · "
            f"{_fmt_weight_trim(rec['first_weight'])} {rec['unit']} — 체류차량 등록. "
            "출차 후 [2차(F6)] → [계량(F8)]", 8000,
        )

    def _find_target_waiting(self) -> Optional[Dict[str, Any]]:
        """2차 계량 대상: 폼의 차량번호로 우선 찾고, 없으면 선택된 체류차량."""
        vehicle = self.vehicle_edit.text().strip()
        rec: Optional[Dict[str, Any]] = None
        if vehicle:
            rec = self.db.find_waiting_by_vehicle(vehicle)
        if rec is None and self._selected_waiting_id is not None:
            cand = self.db.get(self._selected_waiting_id)
            if cand is not None and cand["status"] == STATUS_WAITING:
                rec = cand
        return rec

    def _do_complete_second(self) -> None:
        """2차(영차) 계량 완료 → 실중량 계산 → 계량증명서 자동 출력."""
        rec = self._find_target_waiting()
        if rec is None:
            if not self.db.get_waiting():
                QMessageBox.warning(
                    self, "체류차량 없음",
                    "1차 계량 후 미출차 상태인 체류차량이 없습니다.\n"
                    "먼저 [1차(F5)] → [계량(F8)]로 1차 계량을 저장하세요.",
                )
            else:
                QMessageBox.warning(
                    self, "차량 선택",
                    "2차 계량할 차량을 특정할 수 없습니다.\n\n"
                    "좌측 상단 [1차계량 완료 (체류)] 목록에서 차량을 클릭하거나,\n"
                    "차량번호를 정확히 입력하세요.",
                )
                self.waiting_table.setFocus()
            return
        src = self._source_weight("second")
        if src is None:
            return
        second, unit = src
        pct = self._loss_pct_value()
        if pct is None:
            QMessageBox.warning(self, "감량 (%)", "감량은 0~100 사이 숫자로 입력하세요.")
            self.loss_pct_edit.setFocus()
            return
        second = float(second)
        rec_unit = rec.get("unit") or "kg"
        if unit and unit != rec_unit:
            try:
                second = convert_weight(second, unit, rec_unit)
            except ValueError as exc:
                QMessageBox.warning(self, "단위 오류", str(exc))
                return

        note = self.note_edit.text().strip() or None
        updated = self.db.complete_second_weighing(
            int(rec["id"]), second, loss_pct=pct, note=note,
            unit_price=(self._current_unit_price() if self.show_price else 0.0),
        )
        self._selected_waiting_id = None
        self._current_record = updated
        self._fill_form_from_record(updated)
        self._set_mode(self._mode_after_complete())
        self.refresh_waiting()
        self.refresh_done()
        self._refresh_completers()
        self._on_report_search(silent=True)
        self._sync_form()

        printed = self._auto_print_slip(updated)
        msg = (
            f"2차 계량 완료: {updated['weigh_no']} · {updated['vehicle_no']} · "
            f"실중량 {_fmt_weight_trim(updated['net_weight'])} {updated['unit']} "
            f"(감량 {_fmt_pct(updated.get('loss_pct'))}%)"
        )
        if printed is True:
            msg += " — 계량증명서 자동 출력"
        elif printed is False:
            msg += " — 기본 프린터 없음, [전표 출력]으로 인쇄하세요"
        self.statusBar().showMessage(msg, 10000)

    def _do_manual_complete(self) -> None:
        """수동 입력(1회계량) — 1차중량·2차중량을 직접 입력해 한 번에 완료."""
        if not self._require_pink_fields():
            return
        raw1 = (self.first_weight_edit.text() or "").strip()
        w1 = _parse_number(raw1)
        if raw1 in ("", "--", "1회") or w1 is None or w1 < 0:
            QMessageBox.warning(self, "1차 중량", "1차중량을 0 이상의 숫자로 입력하세요.")
            self.first_weight_edit.setFocus()
            self.first_weight_edit.selectAll()
            return
        raw2 = (self.second_weight_edit.text() or "").strip()
        if raw2 in ("", "--"):
            w2 = 0.0
        else:
            w2 = _parse_number(raw2)
            if w2 is None or w2 < 0:
                QMessageBox.warning(self, "2차 중량", "2차중량을 0 이상의 숫자로 입력하세요. (없으면 비워 두세요)")
                self.second_weight_edit.setFocus()
                self.second_weight_edit.selectAll()
                return
        pct = self._loss_pct_value()
        if pct is None:
            QMessageBox.warning(self, "감량 (%)", "감량은 0~100 사이 숫자로 입력하세요.")
            self.loss_pct_edit.setFocus()
            return

        fields = self._form_fields()
        price = self._current_unit_price()
        unit = self.db.get_setting("unit") or "kg"
        rid = self.db.save_manual_weighing(
            fields["vehicle_no"], float(w1), float(w2),
            customer=fields["customer"], item=fields["item"],
            driver=fields["driver"], site=fields["site"], note=fields["note"],
            loss_pct=pct, unit_price=price, unit=unit, when=self._form_datetime(),
        )
        rec = self.db.get(rid)
        self._selected_waiting_id = None
        self._current_record = rec
        self._fill_form_from_record(rec)
        self._set_mode(MODE_MANUAL)
        self.refresh_waiting()
        self.refresh_done()
        self._refresh_completers()
        self._on_report_search(silent=True)
        self._sync_form()

        printed = self._auto_print_slip(rec)
        msg = (
            f"1회 계량 완료: {rec['weigh_no']} · {rec['vehicle_no']} · "
            f"실중량 {_fmt_weight_trim(rec['net_weight'])} {rec['unit']} "
            f"(감량 {_fmt_pct(rec.get('loss_pct'))}%)"
        )
        if printed is True:
            msg += " — 계량증명서 자동 출력"
        elif printed is False:
            msg += " — 기본 프린터 없음, [전표 출력]으로 인쇄하세요"
        self.statusBar().showMessage(msg, 10000)

    def _auto_print_slip(self, rec: Dict[str, Any]) -> Optional[bool]:
        """auto_print 설정이 켜져 있으면 기본 프린터로 계량증명서를 바로 인쇄한다.

        반환: None(자동 출력 꺼짐) / True(인쇄함) / False(기본 프린터 없음 등 실패)
        대화상자를 띄우지 않으므로 헤드리스·프린터 없는 환경에서도 멈추지 않는다.
        """
        if not getattr(self, "auto_print", True):
            return None
        try:
            html, fmt = self._build_ticket(rec)
            return exporter.print_html_silent(html, fmt)
        except Exception:
            return False

    # 이전 이름 호환용 (F1/F2/1회 시절 메서드)
    def _on_save_first(self) -> None:
        self._do_save_first()

    def _on_complete_second(self) -> None:
        self._do_complete_second()

    def _on_single_shot(self) -> None:
        self._do_manual_complete()

    # ================================================================== #
    # 체류차량 (좌측 상단 · 1차 계량 후 미출차)
    # ================================================================== #
    def refresh_waiting(self) -> None:
        rows = self.db.get_waiting()
        table = self.waiting_table
        table.blockSignals(True)
        table.setRowCount(0)
        for r in rows:
            i = table.rowCount()
            table.insertRow(i)
            values = [
                str(i + 1),
                r.get("vehicle_no") or "",
                r.get("item") or "",
                r.get("customer") or "",
                _fmt_weight_trim(r.get("first_weight")),
                _hms(r.get("first_time")),
            ]
            for c, v in enumerate(values):
                item = QTableWidgetItem(str(v))
                item.setData(Qt.ItemDataRole.UserRole, r["id"])
                if c == 4:
                    item.setTextAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
                if c in (0, 5):
                    item.setTextAlignment(Qt.AlignmentFlag.AlignCenter)
                if c == 1:
                    f = item.font()
                    f.setBold(True)
                    item.setFont(f)
                    item.setToolTip(f"{r.get('weigh_no','')} · {_day(r.get('first_time'))} {_hms(r.get('first_time'))}"
                                    + (f" · 기사 {r.get('driver')}" if r.get("driver") else ""))
                if c == 5 and r.get("first_time"):
                    item.setToolTip(str(r["first_time"]))
                table.setItem(i, c, item)
        table.blockSignals(False)
        # 삭제된 기록이 선택되어 있었다면 해제
        if self._selected_waiting_id is not None:
            cur = self.db.get(self._selected_waiting_id)
            if cur is None or cur["status"] != STATUS_WAITING:
                self._selected_waiting_id = None
        if self._selected_waiting_id is not None:
            for i in range(table.rowCount()):
                it = table.item(i, 0)
                if it is not None and int(it.data(Qt.ItemDataRole.UserRole)) == self._selected_waiting_id:
                    table.selectRow(i)
                    break
        self._update_mini()

    def _update_mini(self) -> None:
        """현황 3단(체류차량 수 / 금일 계량수 / 금일 계량 총량) + 체류 배지·상태바."""
        waiting_n = self.db.count_waiting()
        today = datetime.now().strftime("%Y-%m-%d")
        today_rows = self.db.search_done(date_from=today, date_to=today)
        net_sum = sum(float(r.get("net_weight") or 0) for r in today_rows)
        self.mini_waiting.setText(f"{waiting_n}건")
        self.mini_done.setText(f"{len(today_rows)}건")
        self.mini_net.setText(f"{_fmt_weight_trim(round(net_sum, 3))} kg")
        if hasattr(self, "status_waiting"):
            self.status_waiting.setText(f"체류 데이터 {waiting_n}건")
        if hasattr(self, "waiting_count_badge"):
            self.waiting_count_badge.setText(f"체류 {waiting_n}건")

    def _on_waiting_clicked(self, row: int, _col: int) -> None:
        item = self.waiting_table.item(row, 0)
        if item is None:
            return
        rid = item.data(Qt.ItemDataRole.UserRole)
        rec = self.db.get(int(rid))
        if rec is None:
            return
        self._selected_waiting_id = int(rec["id"])
        self._current_record = rec
        self.done_table.clearSelection()
        self.report_table.clearSelection()
        self._fill_form_from_record(rec)
        self._set_mode(MODE_SECOND)
        self._sync_form()
        self.statusBar().showMessage(
            f"{rec['weigh_no']} · {rec['vehicle_no']} 선택 — 2차 대기. 중량이 안정(ST)되면 [계량(F8)]", 6000,
        )

    def _on_refresh_main(self) -> None:
        self.refresh_waiting()
        self.refresh_done()
        self._sync_form()
        self.statusBar().showMessage("체류차량·계량완료내역을 새로고침했습니다.", 3000)

    def _selected_waiting_from_table(self) -> Optional[int]:
        items = self.waiting_table.selectedItems()
        if not items:
            return None
        it = self.waiting_table.item(items[0].row(), 0)
        if it is None:
            return None
        return int(it.data(Qt.ItemDataRole.UserRole))

    def _on_edit_waiting(self) -> None:
        rid = self._selected_waiting_from_table()
        if rid is None:
            QMessageBox.information(self, "차량정보 수정", "수정할 체류차량을 체류차량 표에서 먼저 선택하세요.")
            return
        rec = self.db.get(rid)
        if rec is None:
            return
        dlg = _EditDialog(rec, self, show_price=self.show_price)
        if dlg.exec() != QDialog.DialogCode.Accepted:
            return
        vals = dlg.values()
        if vals is None:
            return
        updated = self.db.update_record(rid, **vals)
        self._current_record = updated
        self._fill_form_from_record(updated)
        self.refresh_waiting()
        self.refresh_done()
        self._refresh_completers()
        self._sync_form()
        self.statusBar().showMessage(
            f"차량정보 수정 저장: {updated['weigh_no']} · {updated['vehicle_no']}", 5000,
        )

    # ================================================================== #
    # 완료 내역 (우측 하단)
    # ================================================================== #
    def refresh_done(self) -> None:
        date_from = self.range_from.date().toString("yyyy-MM-dd")
        date_to = self.range_to.date().toString("yyyy-MM-dd")
        if date_from > date_to:
            date_from, date_to = date_to, date_from
        rows = self.db.search_done(date_from=date_from, date_to=date_to)
        self._done_rows = rows
        self._populate_done_table(self.done_table, rows)

    def _on_done_search_clicked(self) -> None:
        d1 = self.range_from.date().toString("yyyy-MM-dd")
        d2 = self.range_to.date().toString("yyyy-MM-dd")
        if d1 > d2:
            QMessageBox.warning(self, "기간", "시작일이 종료일보다 늦습니다.")
            return
        self.refresh_done()
        self.statusBar().showMessage(f"완료 내역 {len(self._done_rows)}건 조회 ({d1} ~ {d2})", 3000)

    def _on_done_excel(self) -> None:
        date_from = self.range_from.date().toString("yyyy-MM-dd")
        date_to = self.range_to.date().toString("yyyy-MM-dd")
        self._export_rows_excel(self._done_rows, date_from, date_to)

    def _populate_done_table(self, table: QTableWidget, rows: List[Dict[str, Any]]) -> None:
        show = bool(self.show_price)
        if table.columnCount() != len(done_headers(show)):
            self._configure_done_table(table)
        table.blockSignals(True)
        table.setRowCount(0)
        for idx, r in enumerate(rows):
            i = table.rowCount()
            table.insertRow(i)
            single = bool(r.get("single_shot"))
            t = r.get("second_time") or r.get("first_time") or ""
            if single:
                w2 = "1회"
            elif r.get("second_weight") is not None:
                w2 = _fmt_weight_trim(r.get("second_weight"))
            else:
                w2 = "-"
            values = [
                str(idx + 1),
                _day(t),
                r.get("vehicle_no") or "",
                _hms(r.get("first_time")),
                _fmt_weight_trim(r.get("first_weight")),
                _hms(r.get("second_time")) if r.get("second_time") else "-",
                w2,
                _fmt_weight_trim(r.get("net_weight")),
                r.get("customer") or "",
                r.get("item") or "",
            ]
            if show:
                values.append(_fmt_weight_trim(r.get("unit_price") or 0))
                values.append(f"{int(r.get('amount') or 0):,}")
            for c, v in enumerate(values):
                item = QTableWidgetItem(str(v))
                item.setData(Qt.ItemDataRole.UserRole, r["id"])
                if c in (4, 6, 7):
                    item.setTextAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
                if c in (0, 3, 5):
                    item.setTextAlignment(Qt.AlignmentFlag.AlignCenter)
                if show and c in (10, 11):
                    item.setTextAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
                if c == 2:
                    f = item.font()
                    f.setBold(True)
                    item.setFont(f)
                table.setItem(i, c, item)
        table.blockSignals(False)

    def _on_done_clicked(self, row: int, _col: int) -> None:
        item = self.done_table.item(row, 0)
        if item is None:
            return
        rid = int(item.data(Qt.ItemDataRole.UserRole))
        rec = self.db.get(rid)
        if rec is None:
            return
        self._current_record = rec
        self._selected_waiting_id = None
        self.waiting_table.clearSelection()
        self.report_table.clearSelection()
        self._fill_form_from_record(rec)
        self._sync_form()
        self.statusBar().showMessage(
            f"{rec['weigh_no']} 선택 — [전표 출력](F3) 또는 [전표 재발행]으로 다시 인쇄할 수 있습니다."
        )

    def _selected_done_id(self) -> Optional[int]:
        items = self.done_table.selectedItems()
        if not items:
            return None
        it = self.done_table.item(items[0].row(), 0)
        if it is None:
            return None
        return int(it.data(Qt.ItemDataRole.UserRole))

    def _on_edit_done(self) -> None:
        rid = self._selected_done_id()
        if rid is None:
            QMessageBox.information(self, "차량정보 수정", "수정할 완료 기록을 완료 내역 표에서 먼저 선택하세요.")
            return
        rec = self.db.get(rid)
        if rec is None:
            return
        dlg = _EditDialog(rec, self, show_price=self.show_price)
        if dlg.exec() != QDialog.DialogCode.Accepted:
            return
        vals = dlg.values()
        if vals is None:
            return
        self._apply_edit_done(rid, vals)

    def _apply_edit_done(self, rid: int, values: Dict[str, Any]) -> Optional[Dict[str, Any]]:
        """완료 기록 수정값을 DB에 반영하고 화면 전체를 갱신한다 (대화상자 없이도 호출 가능)."""
        updated = self.db.update_record(rid, **values)
        self._current_record = updated
        self._fill_form_from_record(updated)
        self.refresh_waiting()
        self.refresh_done()
        self._on_report_search(silent=True)
        self._refresh_completers()
        self._sync_form()
        self.statusBar().showMessage(
            f"차량정보 수정 저장: {updated['weigh_no']} · 실중량 {_fmt_weight_trim(updated['net_weight'])} {updated['unit']}", 5000,
        )
        return updated

    def _on_delete_done(self) -> None:
        rid = self._selected_done_id()
        if rid is None:
            QMessageBox.information(self, "삭제", "삭제할 완료 기록을 완료 내역 표에서 먼저 선택하세요.")
            return
        rec = self.db.get(rid)
        if rec is None:
            return
        ans = QMessageBox.question(
            self, "계량 삭제",
            f"완료 기록 {rec['weigh_no']} ({rec['vehicle_no']}) 을(를) 삭제할까요?\n삭제하면 되돌릴 수 없습니다.",
            QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
            QMessageBox.StandardButton.No,
        )
        if ans != QMessageBox.StandardButton.Yes:
            return
        self._delete_record(rid)

    def _delete_record(self, rid: int) -> bool:
        rec = self.db.get(rid)
        ok = self.db.delete_record(rid)
        if rec is not None and self._current_record is not None \
                and int(self._current_record.get("id", -1)) == int(rid):
            self._current_record = None
            self._selected_waiting_id = None
            self._clear_form(silent=True)
        self.refresh_waiting()
        self.refresh_done()
        self._on_report_search(silent=True)
        if rec is not None:
            self.statusBar().showMessage(f"기록 {rec['weigh_no']} 삭제됨", 4000)
        return ok

    def _on_reprint_done(self) -> None:
        rid = self._selected_done_id()
        if rid is None:
            QMessageBox.information(self, "전표 재발행", "재발행할 완료 기록을 완료 내역 표에서 먼저 선택하세요.")
            return
        rec = self.db.get(rid)
        if rec is None:
            return
        self._current_record = rec
        self._fill_form_from_record(rec)
        self._on_print_ticket()

    # ------------------------------------------------------------------ #
    def _on_cancel_waiting(self) -> None:
        items = self.waiting_table.selectedItems()
        if not items:
            QMessageBox.information(self, "체류차량 삭제", "삭제할 체류차량을 표에서 먼저 선택하세요.")
            return
        rid = int(self.waiting_table.item(items[0].row(), 0).data(Qt.ItemDataRole.UserRole))
        rec = self.db.get(rid)
        if rec is None:
            return
        ans = QMessageBox.question(
            self, "체류차량 삭제",
            f"미출차 기록 {rec['weigh_no']} ({rec['vehicle_no']}) 을(를) 삭제할까요?\n삭제하면 되돌릴 수 없습니다.",
            QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
            QMessageBox.StandardButton.No,
        )
        if ans != QMessageBox.StandardButton.Yes:
            return
        self._delete_record(rid)

    # ================================================================== #
    # 보고서/검색 탭
    # ================================================================== #
    def _set_default_report_range(self) -> None:
        today = QDate.currentDate()
        self.date_from.setDate(QDate(today.year(), today.month(), 1))
        self.date_to.setDate(today)

    def _on_today_clicked(self) -> None:
        today = QDate.currentDate()
        self.date_from.setDate(today)
        self.date_to.setDate(today)
        self._on_report_search()

    def _on_month_clicked(self) -> None:
        self._set_default_report_range()
        self._on_report_search()

    def _on_report_search(self, silent: bool = False) -> None:
        date_from = self.date_from.date().toString("yyyy-MM-dd")
        date_to = self.date_to.date().toString("yyyy-MM-dd")
        if date_from > date_to:
            if not silent:
                QMessageBox.warning(self, "기간", "시작일이 종료일보다 늦습니다.")
            return
        rows = self.db.search_done(
            date_from=date_from, date_to=date_to,
            vehicle_no=self.flt_vehicle.text().strip() or None,
            customer=self.flt_customer.text().strip() or None,
            item=self.flt_item.text().strip() or None,
        )
        self._search_results = rows
        self._populate_done_table(self.report_table, rows)
        totals = self.db.totals(rows)
        if rows:
            text = (
                f"완료 {totals['count']}건  ·  실중량 합계 {_fmt_weight_trim(totals['net_weight'])} kg"
            )
            if self.show_price:
                text += f"  ·  금액 합계 {int(totals.get('amount') or 0):,} 원"
            text += f"  ({date_from} ~ {date_to})"
            self.summary_label.setText(text)
        else:
            self.summary_label.setText(f"검색 결과가 없습니다. ({date_from} ~ {date_to})")
        if not silent:
            self.statusBar().showMessage(f"보고서 검색: 완료 내역 {len(rows)}건", 3000)

    def _on_report_clicked(self, row: int, _col: int) -> None:
        item = self.report_table.item(row, 0)
        if item is None:
            return
        rid = int(item.data(Qt.ItemDataRole.UserRole))
        rec = self.db.get(rid)
        if rec is None:
            return
        self._current_record = rec
        self._selected_waiting_id = None
        self.waiting_table.clearSelection()
        self.done_table.clearSelection()
        self._fill_form_from_record(rec)
        self._sync_form()
        self.statusBar().showMessage(
            f"{rec['weigh_no']} 선택 — [선택 계량표 인쇄 / 미리보기] 또는 F3 으로 재인쇄할 수 있습니다."
        )

    def _export_rows_excel(self, rows: List[Dict[str, Any]], date_from: str, date_to: str) -> None:
        if not rows:
            QMessageBox.information(self, "엑셀 내보내기", "내보낼 완료 기록이 없습니다. 먼저 [기간조회] 또는 [검색]을 누르세요.")
            return
        default_name = exporter.default_excel_filename(date_from, date_to)
        start_dir = self._downloads_dir()
        path, _ = QFileDialog.getSaveFileName(
            self, "엑셀 파일 저장", os.path.join(start_dir, default_name),
            "Excel 통합문서 (*.xlsx)",
        )
        if not path:
            return
        if not path.lower().endswith(".xlsx"):
            path += ".xlsx"
        try:
            exporter.export_excel(rows, path, self.db.get_settings())
        except Exception as exc:  # pragma: no cover - 파일 잠김 등
            QMessageBox.critical(self, "엑셀 저장 실패", f"엑셀 파일을 저장하지 못했습니다.\n\n{exc}")
            return
        self.statusBar().showMessage(f"엑셀 저장 완료: {path}", 8000)
        QMessageBox.information(
            self, "엑셀 저장 완료",
            f"완료 내역 {len(rows)}건을 엑셀로 저장했습니다.\n\n{path}",
        )

    def _on_export_excel(self) -> None:
        date_from = self.date_from.date().toString("yyyy-MM-dd")
        date_to = self.date_to.date().toString("yyyy-MM-dd")
        self._export_rows_excel(self._search_results, date_from, date_to)

    @staticmethod
    def _downloads_dir() -> str:
        from PySide6.QtCore import QStandardPaths
        d = QStandardPaths.writableLocation(QStandardPaths.StandardLocation.DownloadLocation)
        if d and os.path.isdir(d):
            return d
        return os.path.expanduser("~")

    # ================================================================== #
    # 인쇄 / PDF
    # ================================================================== #
    def _current_print_format(self) -> str:
        return self.print_format_combo.currentData() or "A4_3"

    def _build_ticket(self, rec: Dict[str, Any]) -> tuple[str, str]:
        fmt = self._current_print_format()
        html = exporter.build_ticket_html(rec, self.db.get_settings(), fmt)
        return html, fmt

    def _on_print_format_changed(self, _idx: int) -> None:
        fmt = self.print_format_combo.currentData() or "A4_3"
        self.db.set_setting("print_format", fmt)
        i = self.set_print_format.findData(fmt)
        if i >= 0:
            self.set_print_format.blockSignals(True)
            self.set_print_format.setCurrentIndex(i)
            self.set_print_format.blockSignals(False)
        self.statusBar().showMessage(
            f"인쇄 양식을 {PRINT_FORMAT_LABELS.get(fmt, fmt)} 양식으로 바꿨습니다.", 3000
        )

    def _require_current_record(self) -> Optional[Dict[str, Any]]:
        rec = self._current_record
        if rec is None:
            QMessageBox.information(
                self, "전표 출력",
                "출력할 기록이 없습니다.\n\n계량을 저장하거나, 체류차량 / 완료 내역 표에서 "
                "기록을 먼저 클릭해 선택하세요.",
            )
            return None
        fresh = self.db.get(int(rec["id"]))
        self._current_record = fresh or rec
        return self._current_record

    def _on_print_ticket(self) -> None:
        rec = self._require_current_record()
        if rec is None:
            return
        html, fmt = self._build_ticket(rec)
        try:
            exporter.print_preview(html, fmt, self)
        except Exception as exc:  # pragma: no cover
            QMessageBox.critical(self, "인쇄 오류", f"인쇄 미리보기를 열지 못했습니다.\n\n{exc}")
            return
        self.statusBar().showMessage(
            f"계량증명서 미리보기 — {rec['weigh_no']} ({PRINT_FORMAT_LABELS.get(fmt, fmt)})", 5000
        )

    def _on_print_selected_done(self) -> None:
        items = self.report_table.selectedItems()
        if not items:
            QMessageBox.information(self, "계량표 인쇄", "보고서 표에서 다시 인쇄할 기록을 먼저 선택하세요.")
            return
        rid = int(self.report_table.item(items[0].row(), 0).data(Qt.ItemDataRole.UserRole))
        rec = self.db.get(rid)
        if rec is None:
            return
        self._current_record = rec
        self._on_print_ticket()

    def _on_save_pdf(self) -> None:
        rec = self._require_current_record()
        if rec is None:
            return
        html, fmt = self._build_ticket(rec)
        tag = {"80mm": "80mm", "A4": "A4", "A4_3": "A4_3연"}.get(fmt, "A4")
        default_name = f"계량증명서_{rec['weigh_no']}_{tag}.pdf"
        path, _ = QFileDialog.getSaveFileName(
            self, "계량증명서 PDF 저장", os.path.join(self._downloads_dir(), default_name),
            "PDF 파일 (*.pdf)",
        )
        if not path:
            return
        if not path.lower().endswith(".pdf"):
            path += ".pdf"
        try:
            exporter.html_to_pdf(html, path, fmt)
        except Exception as exc:
            QMessageBox.critical(self, "PDF 저장 실패", f"PDF 를 저장하지 못했습니다.\n\n{exc}")
            return
        self.statusBar().showMessage(f"PDF 저장 완료: {path}", 8000)
        QMessageBox.information(self, "PDF 저장 완료", f"계량증명서 PDF 를 저장했습니다.\n\n{path}")

    def _on_print_list(self) -> None:
        rows = self._search_results
        if not rows:
            QMessageBox.information(self, "목록 인쇄", "인쇄할 검색 결과가 없습니다. 먼저 [검색]을 누르세요.")
            return
        date_from = self.date_from.date().toString("yyyy-MM-dd")
        date_to = self.date_to.date().toString("yyyy-MM-dd")
        html = exporter.build_list_html(
            rows, self.db.get_settings(), date_from=date_from, date_to=date_to,
        )
        try:
            exporter.print_preview(html, "A4L", self)
        except Exception as exc:  # pragma: no cover
            QMessageBox.critical(self, "인쇄 오류", f"인쇄 미리보기를 열지 못했습니다.\n\n{exc}")

    # ================================================================== #
    # 환경설정
    # ================================================================== #
    def _load_settings_into_form(self) -> None:
        st = self.db.get_settings()
        self._settings_loading = True
        try:
            self.set_company.setText(st.get("company_name", ""))
            self.set_bizno.setText(st.get("business_no", ""))
            self.set_ceo.setText(st.get("ceo_name", ""))
            self.set_phone.setText(st.get("phone", ""))
            self.set_fax.setText(st.get("fax", ""))
            self.set_address.setText(st.get("address", ""))
            i = self.set_unit.findData(st.get("unit", "kg"))
            self.set_unit.setCurrentIndex(i if i >= 0 else 0)
            i = self.set_price_unit.findData(st.get("price_unit", "kg"))
            self.set_price_unit.setCurrentIndex(i if i >= 0 else 0)
            self._refresh_ports()
            self.set_port.setCurrentText(st.get("com_port", "COM1"))
            i = self.set_baud.findData(int(float(st.get("baudrate", "9600"))))
            self.set_baud.setCurrentIndex(i if i >= 0 else 0)
            fmt = st.get("print_format", "A4_3")
            i = self.set_print_format.findData(fmt)
            self.set_print_format.setCurrentIndex(i if i >= 0 else 0)
            self.set_prefix.setText(st.get("weigh_prefix", "W"))
            self.set_ticket_note.setText(st.get("ticket_note", ""))
            self.set_show_price.setChecked(self._bool_setting("show_price", False))
            self.set_auto_print.setChecked(self._bool_setting("auto_print", True))

            i = self.print_format_combo.findData(fmt)
            self.print_format_combo.blockSignals(True)
            self.print_format_combo.setCurrentIndex(i if i >= 0 else 0)
            self.print_format_combo.blockSignals(False)
        finally:
            self._settings_loading = False
        self._apply_title()

    def _on_save_settings(self) -> None:
        baud = self.set_baud.currentData() or 9600
        values = {
            "company_name": self.set_company.text().strip() or "전자저울 전북총판",
            "business_no": self.set_bizno.text().strip(),
            "ceo_name": self.set_ceo.text().strip(),
            "phone": self.set_phone.text().strip(),
            "fax": self.set_fax.text().strip(),
            "address": self.set_address.text().strip(),
            "unit": self.set_unit.currentData() or "kg",
            "price_unit": self.set_price_unit.currentData() or "kg",
            "com_port": self.set_port.currentText().strip() or "COM1",
            "baudrate": str(baud),
            "print_format": self.set_print_format.currentData() or "A4_3",
            "weigh_prefix": (self.set_prefix.text().strip() or "W"),
            "ticket_note": self.set_ticket_note.text().strip(),
            "show_price": "1" if self.set_show_price.isChecked() else "0",
            "auto_print": "1" if self.set_auto_print.isChecked() else "0",
        }
        old_unit = self.db.get_setting("unit")
        old_show = self.show_price
        self.db.set_settings(values)
        self._apply_settings_flags()
        self._apply_title()
        self._refresh_ports()
        fmt = values["print_format"]
        i = self.print_format_combo.findData(fmt)
        self.print_format_combo.blockSignals(True)
        self.print_format_combo.setCurrentIndex(i if i >= 0 else 0)
        self.print_format_combo.blockSignals(False)
        if old_show != self.show_price:
            self._apply_show_price(refresh=True)
        if old_unit != values["unit"]:
            self.statusBar().showMessage(
                f"기본 계량 단위가 {values['unit']} 로 바뀌었습니다. "
                "새 계량부터 적용됩니다 (이전 기록은 저장 당시 단위 유지).", 6000,
            )
        elif old_show != self.show_price:
            self.statusBar().showMessage(
                "단가·금액 표시를 " + ("켰습니다." if self.show_price else "껐습니다."), 4000,
            )
        else:
            self.statusBar().showMessage("환경설정을 저장했습니다.", 4000)
        self._sync_form()
        QMessageBox.information(self, "설정 저장", "환경설정을 저장했습니다.")

    def _apply_show_price(self, refresh: bool = True) -> None:
        """show_price 설정에 맞춰 단가·금액 입력칸과 표 열을 보이거나 숨긴다."""
        show = bool(self.show_price)
        if hasattr(self, "price_panel"):
            self.price_panel.setVisible(show)
        for table in (getattr(self, "done_table", None), getattr(self, "report_table", None)):
            if table is not None:
                self._configure_done_table(table)
        if refresh:
            self.refresh_done()
            self._on_report_search(silent=True)
        self._recalc_preview()

    # ================================================================== #
    # 종료
    # ================================================================== #
    def shutdown(self) -> None:
        try:
            self._timer.stop()
        except Exception:
            pass
        try:
            self._clock_timer.stop()
        except Exception:
            pass
        try:
            if self._reader is not None:
                self._reader.stop()
                self._reader = None
        except Exception:
            pass
        try:
            if self._sim is not None:
                self._sim.stop()
                self._sim = None
        except Exception:
            pass
        try:
            self.db.close()
        except Exception:
            pass

    def closeEvent(self, event):  # noqa: N802
        self.shutdown()
        super().closeEvent(event)


__all__ = [
    "MainWindow", "WAITING_HEADERS", "DONE_HEADERS", "PRICE_HEADERS",
    "done_headers", "MODE_FIRST", "MODE_SECOND", "MODE_MANUAL",
]
