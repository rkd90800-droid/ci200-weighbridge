# -*- coding: utf-8 -*-
"""CI-200 차량 계근(계근대) 프로그램 메인 창 — 무인 차량계량 관리 시스템 UI 배치.

화면 배치 (현장 영상 frame_1.jpg 의 3존 구조 기준)
--------------------------------------------------
- 상단: 얇은 메뉴/탭줄(차량계량 · 보고서/검색 · 환경설정) + 타이틀 배너(설정의 회사명 자동 반영)
        + 얇은 통신/장비 바(COM 포트 · 속도 · [연결] · [시뮬레이터], 시뮬레이터 ON일 때만 조작 줄)
- 차량계량 화면 (좌 약 25% : 우 약 75%)
  · 좌측 「차량정보」: [수기 계량] 토글 + 계량일자·차량번호 *·거래처·품목·기사명·감량(%)·비고
    + 3단 계량 표시 박스(1차(공차)계량 / 2차(영차)계량 / 실중량)
    + 2줄 버튼([1차 저장 (F1)] [2차 완료 (F2)] [1회] / [전표 출력 (F3)] [PDF] [초기화])
  · 우측 상단: 현황 3단(체류차량 수 · 금일 계량수 · 금일 계량 총량)
               + 통신/상태 LED 램프(TX/RX · 연결 · ST · US · OL)
               + 초대형 LED 중량판(차량진입 / 중량안정 + CI-200 실시간 중량)
  · 우측 중단: 「체류차량」 세로 라벨 + [차량정보 수정] [공차 데이터 삭제] [새로고침] + 표
  · 우측 하단: 「계량완료내역」 세로 라벨 + [차량정보 수정] [전표 재발행] [삭제]
               + 계량 일자 [시작일 ~ 종료일] [조회] [엑셀] + 표
- 맨 아래 상태바: `CI-200 연결` [정상 / 미연결] · `체류 데이터 N건` · 양식 · 실시간 시계

단가·금액은 화면·표·인쇄·엑셀 어디에도 넣지 않는다 (DB 컬럼만 호환 유지).
"""

from __future__ import annotations

import os
import queue
from datetime import datetime
from typing import Any, Dict, List, Optional

from PySide6.QtCore import QDate, Qt, QTimer, QStringListModel
from PySide6.QtWidgets import (
    QAbstractItemView, QComboBox, QCompleter, QDateEdit, QDialog,
    QDialogButtonBox, QFileDialog, QFormLayout, QFrame, QGridLayout, QGroupBox,
    QHBoxLayout, QHeaderView, QLabel, QLineEdit, QMainWindow, QMessageBox,
    QPushButton, QSizePolicy, QStackedWidget, QTabBar, QTableWidget,
    QTableWidgetItem, QVBoxLayout, QWidget,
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

TAB_MAIN = 0          # 차량계량 (무인 차량계량 관리 시스템 메인 화면)
TAB_REPORT = 1        # 보고서/검색 (상세 검색·엑셀·목록 인쇄)
TAB_SETTINGS = 2      # 환경설정
TAB_TITLES = ["차량계량", "보고서/검색", "환경설정"]

# 체류차량(1차 계량 후 미출차) 표 머리글
WAITING_HEADERS = ["No", "공차일자", "시간", "차량번호", "중량", "거래처", "품목", "기사명"]
# 계량완료내역(2차 계량 완료) 표 머리글 — 단가·금액 열은 없다
DONE_HEADERS = [
    "No", "계량일자", "차량번호", "공차시간", "공차중량",
    "영차시간", "영차중량", "실중량", "거래처", "품목",
]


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
    """완료 기록 계량 수정 대화상자 (차량·거래처·품목·기사·현장·비고·감량·중량)."""

    def __init__(self, rec: Dict[str, Any], parent: Optional[QWidget] = None):
        super().__init__(parent)
        self._rec = rec
        self._single = bool(rec.get("single_shot"))
        self._waiting = rec.get("status") == STATUS_WAITING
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
        if self._single or self._waiting:
            self.w2.setReadOnly(True)
        self.loss_pct.setToolTip("0~100 (%)")
        self.w1.setToolTip("1차 중량 (kg)")
        self.w2.setToolTip("2차 중량 (kg)")

        form.addRow("차량번호", self.vehicle)
        form.addRow("거래처", self.customer)
        form.addRow("품목", self.item)
        form.addRow("기사명", self.driver)
        form.addRow("소재지 / 현장", self.site)
        form.addRow("1차 중량", self.w1)
        form.addRow("2차 중량", self.w2)
        form.addRow("감량 (%)", self.loss_pct)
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
        if w1 is None or w1 < 0 or w2 is None or w2 < 0:
            return None
        if pct is None:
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

        self.setWindowTitle("CI-200 차량 계량 관리 — 전자저울 전북총판")
        self.resize(1440, 900)
        self.setMinimumSize(1200, 760)
        self.setStyleSheet(STYLE)

        self._build_ui()
        self._wire_signals()
        self._load_settings_into_form()
        self._refresh_ports(initial=True)
        self._refresh_completers()
        self._set_default_report_range()
        self._update_clock()
        self._clear_form(silent=True)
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
        self.print_format_combo.addItem("A4", "A4")
        self.print_format_combo.addItem("80mm", "80mm")
        self.print_format_combo.setMaximumWidth(84)
        self.print_format_combo.setToolTip("계량표 인쇄 양식 (A4 보고서 / 80mm 영수증)")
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
        """차량계량 화면 — 좌(차량정보) 25% : 우(현황·LED / 체류차량 / 계량완료내역) 75%."""
        page = QWidget()
        lay = QHBoxLayout(page)
        lay.setContentsMargins(8, 6, 8, 6)
        lay.setSpacing(8)

        left = self._build_vehicle_panel()
        self.vehicle_panel = left
        lay.addWidget(left, 25)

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

        rv.addWidget(self._build_waiting_section(), 4)
        rv.addWidget(self._build_done_section(), 5)

        lay.addWidget(right, 75)
        return page

    @staticmethod
    def _form_label(text: str) -> QLabel:
        q = QLabel(text)
        q.setObjectName("formLabel")
        q.setAlignment(Qt.AlignmentFlag.AlignCenter)
        return q

    # ------------------------------------------------------------------ #
    def _build_vehicle_panel(self) -> QFrame:
        """좌측 세로 패널 「차량정보」."""
        panel = QFrame()
        panel.setObjectName("vehiclePanel")
        panel.setMinimumWidth(336)
        panel.setMaximumWidth(440)
        outer = QVBoxLayout(panel)
        outer.setContentsMargins(0, 0, 0, 0)
        outer.setSpacing(0)

        head = QFrame()
        head.setObjectName("panelHeader")
        hh = QHBoxLayout(head)
        hh.setContentsMargins(10, 5, 8, 5)
        hh.setSpacing(6)
        htitle = QLabel("차량정보")
        htitle.setObjectName("panelHeaderTitle")
        hh.addWidget(htitle)
        hh.addStretch(1)
        self.manual_btn = QPushButton("수기 계량")
        self.manual_btn.setObjectName("manualBtn")
        self.manual_btn.setCheckable(True)
        self.manual_btn.setToolTip(
            "켜면 1차/2차 중량을 키보드로 직접 입력합니다.\n"
            "끄면 CI-200 실시간 중량(ST 안정)을 그대로 씁니다."
        )
        hh.addWidget(self.manual_btn)
        outer.addWidget(head)

        body = QWidget()
        bv = QVBoxLayout(body)
        bv.setContentsMargins(8, 7, 8, 8)
        bv.setSpacing(6)

        g = QGridLayout()
        g.setContentsMargins(0, 0, 0, 0)
        g.setHorizontalSpacing(5)
        g.setVerticalSpacing(4)

        self.date_edit = QDateEdit(QDate.currentDate())
        self.date_edit.setCalendarPopup(True)
        self.date_edit.setDisplayFormat("yyyy-MM-dd")
        self.date_edit.setObjectName("formEdit")

        self.vehicle_edit = QLineEdit()
        self.vehicle_edit.setObjectName("vehicleEdit")
        self.vehicle_edit.setPlaceholderText("예: 82가1234")

        self.customer_edit = QLineEdit()
        self.customer_edit.setObjectName("formEdit")
        self.customer_edit.setPlaceholderText("거래처")

        self.item_edit = QLineEdit()
        self.item_edit.setObjectName("formEdit")
        self.item_edit.setPlaceholderText("품목")

        self.driver_edit = QLineEdit()
        self.driver_edit.setObjectName("formEdit")
        self.driver_edit.setPlaceholderText("기사명")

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
        self.note_edit.setPlaceholderText("비고")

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
            ("계량일자", self.date_edit),
            ("차량번호 *", self.vehicle_edit),
            ("거래처", self.customer_edit),
            ("품목", self.item_edit),
            ("기사명", self.driver_edit),
            ("감량(%)", loss_cell),
            ("비고", self.note_edit),
        ]
        for r, (label, widget) in enumerate(form_rows):
            lab = self._form_label(label)
            lab.setFixedWidth(72)
            g.addWidget(lab, r, 0)
            g.addWidget(widget, r, 1)
        g.setColumnStretch(1, 1)
        bv.addLayout(g)

        # ---- 3단 계량 표시 박스: 1차(공차)계량 / 2차(영차)계량 / 실중량 ----
        self.first_time_edit = QLineEdit("--:--:--")
        self.first_time_edit.setObjectName("timeEdit")
        self.first_time_edit.setReadOnly(True)
        self.first_time_edit.setAlignment(Qt.AlignmentFlag.AlignCenter)

        self.first_weight_edit = QLineEdit("--")
        self.first_weight_edit.setObjectName("weightEdit")
        self.first_weight_edit.setReadOnly(True)
        self.first_weight_edit.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.first_weight_edit.setToolTip("1차(공차) 중량 — [수기 계량]을 켜면 직접 입력할 수 있습니다")
        self.first_unit_label = self._make_unit_label()

        self.second_time_edit = QLineEdit("--:--:--")
        self.second_time_edit.setObjectName("timeEdit")
        self.second_time_edit.setReadOnly(True)
        self.second_time_edit.setAlignment(Qt.AlignmentFlag.AlignCenter)

        self.second_weight_edit = QLineEdit("--")
        self.second_weight_edit.setObjectName("weightEdit")
        self.second_weight_edit.setReadOnly(True)
        self.second_weight_edit.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.second_weight_edit.setToolTip("2차(영차) 중량 — [수기 계량]을 켜면 직접 입력할 수 있습니다")
        self.second_unit_label = self._make_unit_label()

        bv.addWidget(self._build_measure_box(
            "1차(공차)계량", self.first_time_edit, self.first_weight_edit,
            self.first_unit_label, "weightLight"))
        bv.addWidget(self._build_measure_box(
            "2차(영차)계량", self.second_time_edit, self.second_weight_edit,
            self.second_unit_label, "weightDark"))

        net_wrap = QFrame()
        net_wrap.setObjectName("measureBox")
        nv = QVBoxLayout(net_wrap)
        nv.setContentsMargins(0, 0, 0, 0)
        nv.setSpacing(0)
        net_title = QLabel("실중량")
        net_title.setObjectName("measureTitle")
        nv.addWidget(net_title)
        self.net_label = QLabel("-- kg")
        self.net_label.setObjectName("netBox")
        self.net_label.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.net_label.setToolTip("실중량 = |1차 - 2차| - 감량중량")
        nv.addWidget(self.net_label)
        bv.addWidget(net_wrap)

        self.sel_label = QLabel(
            "선택된 기록 없음 — 차량을 입력하고 [1차 저장 (F1)]로 저장하거나, "
            "체류차량 표에서 차량을 클릭하세요."
        )
        self.sel_label.setObjectName("selLabel")
        self.sel_label.setWordWrap(True)
        bv.addWidget(self.sel_label)

        # ---- 버튼 2줄 ------------------------------------------------------
        btns = QGridLayout()
        btns.setContentsMargins(0, 0, 0, 0)
        btns.setHorizontalSpacing(5)
        btns.setVerticalSpacing(5)

        self.first_btn = QPushButton("1차 저장 (F1)")
        self.first_btn.setObjectName("firstBtn")
        self.first_btn.setToolTip("현재 안정(ST) 중량을 1차(공차) 중량으로 저장합니다 (F1)")
        self.second_btn = QPushButton("2차 완료 (F2)")
        self.second_btn.setObjectName("secondBtn")
        self.second_btn.setToolTip("선택한 체류차량의 2차(영차) 중량을 저장하고 실중량을 계산합니다 (F2)")
        self.single_btn = QPushButton("1회")
        self.single_btn.setObjectName("singleBtn")
        self.single_btn.setToolTip("1차·2차 구분 없이 현재 안정 중량을 단발 계량으로 바로 저장합니다")

        self.print_btn = QPushButton("전표 출력 (F3)")
        self.print_btn.setObjectName("printBtn")
        self.print_btn.setToolTip("선택한 기록의 계량표를 인쇄 미리보기로 엽니다 (F3)")
        self.pdf_btn = QPushButton("PDF")
        self.pdf_btn.setObjectName("pdfBtn")
        self.pdf_btn.setToolTip("선택한 기록의 계량표를 PDF 파일로 저장합니다")
        self.clear_btn = QPushButton("초기화")
        self.clear_btn.setObjectName("clearBtn")
        self.clear_btn.setToolTip("입력 칸과 선택을 모두 비웁니다")

        btns.addWidget(self.first_btn, 0, 0)
        btns.addWidget(self.second_btn, 0, 1)
        btns.addWidget(self.single_btn, 0, 2)
        btns.addWidget(self.print_btn, 1, 0)
        btns.addWidget(self.pdf_btn, 1, 1)
        btns.addWidget(self.clear_btn, 1, 2)
        for c in range(3):
            btns.setColumnStretch(c, 1)
        bv.addLayout(btns)
        bv.addStretch(1)
        outer.addWidget(body, 1)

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
        t = QLabel(title)
        t.setObjectName("measureTitle")
        v.addWidget(t)
        v.addWidget(time_edit)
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
    def _build_waiting_section(self) -> QWidget:
        """우측 중단 — 체류차량 세로 라벨 + [차량정보 수정] [공차 데이터 삭제] [새로고침] + 표."""
        sec = QWidget()
        h = QHBoxLayout(sec)
        h.setContentsMargins(0, 0, 0, 0)
        h.setSpacing(4)

        vlabel = QLabel("체\n류\n차\n량")
        vlabel.setObjectName("vSectionTitle")
        vlabel.setAlignment(Qt.AlignmentFlag.AlignHCenter | Qt.AlignmentFlag.AlignTop)
        vlabel.setFixedWidth(30)
        vlabel.setSizePolicy(QSizePolicy.Policy.Fixed, QSizePolicy.Policy.Expanding)
        vlabel.setToolTip("체류차량 — 1차 계량 후 아직 출차하지 않은 차량")
        self.waiting_vertical_label = vlabel
        h.addWidget(vlabel)

        col = QVBoxLayout()
        col.setContentsMargins(0, 0, 0, 0)
        col.setSpacing(4)

        bar = QHBoxLayout()
        bar.setContentsMargins(0, 0, 0, 0)
        bar.setSpacing(4)
        self.waiting_edit_btn = QPushButton("차량정보 수정")
        self.waiting_edit_btn.setToolTip("선택한 체류차량의 차량정보·1차 중량을 고칩니다")
        self.waiting_delete_btn = QPushButton("공차 데이터 삭제")
        self.waiting_delete_btn.setToolTip("선택한 체류차량의 공차 데이터를 삭제합니다 (되돌릴 수 없음)")
        self.waiting_refresh_btn = QPushButton("새로고침")
        self.waiting_refresh_btn.setToolTip("체류차량·계량완료내역을 다시 읽습니다")
        bar.addWidget(self.waiting_edit_btn)
        bar.addWidget(self.waiting_delete_btn)
        bar.addWidget(self.waiting_refresh_btn)
        bar.addStretch(1)
        col.addLayout(bar)

        self.waiting_table = QTableWidget(0, len(WAITING_HEADERS))
        self.waiting_table.setHorizontalHeaderLabels(WAITING_HEADERS)
        self._setup_table(self.waiting_table)
        wh = self.waiting_table.horizontalHeader()
        for i in range(len(WAITING_HEADERS)):
            wh.setSectionResizeMode(i, QHeaderView.ResizeMode.ResizeToContents)
        wh.setSectionResizeMode(5, QHeaderView.ResizeMode.Stretch)   # 거래처
        wh.setSectionResizeMode(6, QHeaderView.ResizeMode.Stretch)   # 품목
        wh.setSectionResizeMode(7, QHeaderView.ResizeMode.Interactive)
        self.waiting_table.setColumnWidth(7, 78)
        col.addWidget(self.waiting_table, 1)

        h.addLayout(col, 1)
        return sec

    # ------------------------------------------------------------------ #
    def _build_done_section(self) -> QWidget:
        """우측 하단 — 계량완료내역 세로 라벨 + 툴바 + 표."""
        sec = QWidget()
        h = QHBoxLayout(sec)
        h.setContentsMargins(0, 0, 0, 0)
        h.setSpacing(4)

        vlabel = QLabel("계\n량\n완\n료\n내\n역")
        vlabel.setObjectName("vSectionTitle")
        vlabel.setAlignment(Qt.AlignmentFlag.AlignHCenter | Qt.AlignmentFlag.AlignTop)
        vlabel.setFixedWidth(30)
        vlabel.setSizePolicy(QSizePolicy.Policy.Fixed, QSizePolicy.Policy.Expanding)
        vlabel.setToolTip("2차 계량 완료 내역")
        self.done_vertical_label = vlabel
        h.addWidget(vlabel)

        col = QVBoxLayout()
        col.setContentsMargins(0, 0, 0, 0)
        col.setSpacing(4)

        bar = QHBoxLayout()
        bar.setContentsMargins(0, 0, 0, 0)
        bar.setSpacing(4)
        self.done_edit_btn = QPushButton("차량정보 수정")
        self.done_edit_btn.setToolTip("선택한 완료 기록의 차량·거래처·품목·감량·중량을 고칩니다")
        self.done_reprint_btn = QPushButton("전표 재발행")
        self.done_reprint_btn.setToolTip("선택한 완료 기록의 계량표를 다시 인쇄/미리보기 합니다")
        self.done_delete_btn = QPushButton("삭제")
        self.done_delete_btn.setToolTip("선택한 완료 기록을 삭제합니다 (되돌릴 수 없음)")
        bar.addWidget(self.done_edit_btn)
        bar.addWidget(self.done_reprint_btn)
        bar.addWidget(self.done_delete_btn)
        bar.addStretch(1)

        rl = QLabel("계량 일자")
        rl.setStyleSheet("font-weight:700; color:#44506a; background:transparent;")
        self.range_from = QDateEdit(QDate.currentDate())
        self.range_to = QDateEdit(QDate.currentDate())
        for d in (self.range_from, self.range_to):
            d.setCalendarPopup(True)
            d.setDisplayFormat("yyyy-MM-dd")
            d.setMinimumWidth(96)
        self.done_search_btn = QPushButton("조회")
        self.done_search_btn.setToolTip("기간으로 완료 내역 다시 조회")
        self.done_excel_btn = QPushButton("엑셀")
        self.done_excel_btn.setToolTip("완료 내역을 엑셀(.xlsx)로 저장")
        bar.addWidget(rl)
        bar.addWidget(self.range_from)
        tilde = QLabel("~")
        tilde.setStyleSheet("background:transparent;")
        bar.addWidget(tilde)
        bar.addWidget(self.range_to)
        bar.addWidget(self.done_search_btn)
        bar.addWidget(self.done_excel_btn)
        col.addLayout(bar)

        self.done_table = QTableWidget(0, len(DONE_HEADERS))
        self.done_table.setHorizontalHeaderLabels(DONE_HEADERS)
        self._setup_table(self.done_table)
        dh = self.done_table.horizontalHeader()
        for i in range(len(DONE_HEADERS)):
            dh.setSectionResizeMode(i, QHeaderView.ResizeMode.ResizeToContents)
        dh.setSectionResizeMode(8, QHeaderView.ResizeMode.Stretch)   # 거래처
        dh.setSectionResizeMode(9, QHeaderView.ResizeMode.Stretch)   # 품목
        col.addWidget(self.done_table, 1)

        h.addLayout(col, 1)
        return sec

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
        hh = self.report_table.horizontalHeader()
        for i in range(len(DONE_HEADERS)):
            hh.setSectionResizeMode(i, QHeaderView.ResizeMode.ResizeToContents)
        hh.setSectionResizeMode(8, QHeaderView.ResizeMode.Stretch)      # 거래처
        hh.setSectionResizeMode(9, QHeaderView.ResizeMode.Stretch)      # 품목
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
        self.set_address = QLineEdit()
        self.set_ticket_note = QLineEdit()

        form_left.addRow("회사명", self.set_company)
        form_left.addRow("사업자번호", self.set_bizno)
        form_left.addRow("대표자", self.set_ceo)
        form_left.addRow("전화번호", self.set_phone)
        form_left.addRow("주소", self.set_address)
        form_left.addRow("계량표 안내문구", self.set_ticket_note)
        cols.addWidget(box_left, 1)

        # ---- 오른쪽: 계량 단위 · 장비 · 인쇄 ---------------------------------
        box_right = QGroupBox("계량 단위 · 장비 · 인쇄 양식")
        form_right = QFormLayout(box_right)
        form_right.setLabelAlignment(Qt.AlignmentFlag.AlignRight)
        form_right.setHorizontalSpacing(10)
        form_right.setVerticalSpacing(6)

        self.set_unit = QComboBox()
        self.set_unit.addItem("kg", "kg")
        self.set_unit.addItem("t (톤)", "t")
        self.set_port = QComboBox()
        self.set_port.setEditable(True)
        self.set_baud = QComboBox()
        for code in sorted(BAUDRATE_TABLE):
            b = BAUDRATE_TABLE[code]
            self.set_baud.addItem(f"{b} bps", b)
        self.set_print_format = QComboBox()
        self.set_print_format.addItem("A4 보고서 양식", "A4")
        self.set_print_format.addItem("80mm 영수증 양식", "80mm")
        self.set_prefix = QLineEdit()

        form_right.addRow("기본 계량 단위", self.set_unit)
        form_right.addRow("COM 포트", self.set_port)
        form_right.addRow("보드레이트", self.set_baud)
        form_right.addRow("인쇄 양식", self.set_print_format)
        form_right.addRow("계량번호 접두어", self.set_prefix)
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
        table.verticalHeader().setDefaultSectionSize(26)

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

        # 좌측 「차량정보」 동작 버튼 (2줄)
        self.first_btn.clicked.connect(self._on_save_first)
        self.second_btn.clicked.connect(self._on_complete_second)
        self.single_btn.clicked.connect(self._on_single_shot)
        self.print_btn.clicked.connect(self._on_print_ticket)
        self.pdf_btn.clicked.connect(self._on_save_pdf)
        self.clear_btn.clicked.connect(self._clear_form)
        self.manual_btn.toggled.connect(self._on_manual_toggled)
        self.print_format_combo.currentIndexChanged.connect(self._on_print_format_changed)

        # 감량·수기 중량 입력 즉시 미리 계산
        self.loss_pct_edit.textChanged.connect(lambda _t: self._recalc_preview())
        self.first_weight_edit.textChanged.connect(lambda _t: self._recalc_preview())
        self.second_weight_edit.textChanged.connect(lambda _t: self._recalc_preview())

        # 탭
        self.tab_bar.currentChanged.connect(self._on_tab_changed)

        # 체류차량
        self.waiting_table.cellClicked.connect(self._on_waiting_clicked)
        self.waiting_edit_btn.clicked.connect(self._on_edit_waiting)
        self.waiting_delete_btn.clicked.connect(self._on_cancel_waiting)
        self.waiting_refresh_btn.clicked.connect(self._on_refresh_main)

        # 계량완료내역 (메인 화면 우측 하단)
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
    # 단축키 (F1/F2/F3)
    # ================================================================== #
    def keyPressEvent(self, event):  # noqa: N802 (Qt 이름)
        if event.key() == Qt.Key.Key_F1:
            self._on_save_first()
            return
        if event.key() == Qt.Key.Key_F2:
            self._on_complete_second()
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

    def _recalc_preview(self) -> None:
        """입력 칸의 1차/2차 중량과 감량(%)으로 감량중량·실중량을 미리 계산한다."""
        w1 = _parse_number(self.first_weight_edit.text())
        w2_raw = (self.second_weight_edit.text() or "").strip()
        if w2_raw == "1회":
            w2 = 0.0
        else:
            w2 = _parse_number(w2_raw)
            if w2 is None and self.manual_btn.isChecked():
                # 수기 모드에서 2차 칸이 비어 있으면 0(공차)으로 본다 (1회 단발·사진과 같은 계산)
                w2 = 0.0
        pct = self._loss_pct_value()
        if pct is None:
            pct = 0.0
        if w1 is None or w2 is None or w1 < 0 or w2 < 0:
            self.loss_weight_label.setText("0 kg")
            self.net_label.setText("-- kg")
            return
        base = calc_net_weight(w1, w2)
        loss = calc_loss_weight(base, pct)
        net = max(0.0, base - loss)
        self.loss_weight_label.setText(f"{_fmt_weight_trim(loss)} kg")
        self.net_label.setText(f"{_fmt_weight_trim(net)} kg")

    def _sync_form(self) -> None:
        """수신 프레임·선택 기록 변화에 맞춰 읽기전용 실시간 칸들을 갱신한다.

        사용자가 입력하는 칸(차량·거래처·품목·기사·비고·감량·수기 중량)은 건드리지 않는다.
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
                "선택된 기록 없음 — 차량을 입력하고 [1차 저장 (F1)]로 저장하거나, "
                "체류차량 표에서 차량을 클릭하세요."
            )
        elif rec.get("status") == STATUS_WAITING:
            self.sel_label.setText(
                f"▣ 2차 계량 대상: {rec['weigh_no']} · {rec['vehicle_no']} · "
                f"1차 {_fmt_weight_trim(rec['first_weight'])} {rec['unit']} ({_hms(rec['first_time'])})"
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
        self._sync_form()
        if checked:
            self.statusBar().showMessage(
                "수기 계량 ON — 1차/2차 중량 칸에 키보드로 직접 입력하세요. (다시 누르면 CI-200 실시간 연동)", 6000,
            )
        else:
            self.statusBar().showMessage("수기 계량 OFF — CI-200 실시간 중량을 사용합니다.", 4000)

    def _clear_form(self, silent: bool = False) -> None:
        for e in (self.vehicle_edit, self.customer_edit,
                  self.item_edit, self.driver_edit, self.note_edit):
            e.clear()
        self.date_edit.setDate(QDate.currentDate())
        self.loss_pct_edit.setText("0")
        self.first_time_edit.setText("--:--:--")
        self.second_time_edit.setText("--:--:--")
        self.first_weight_edit.setText("--")
        self.second_weight_edit.setText("--")
        self.loss_weight_label.setText("0 kg")
        self.net_label.setText("-- kg")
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
    # 중량 소스 (CI-200 ST 프레임 또는 수기 입력)
    # ================================================================== #
    def _stable_frame_or_warn(self) -> Optional[CI200Frame]:
        f = self._last_frame
        if f is None:
            QMessageBox.warning(
                self, "중량 없음",
                "현재 저울 중량이 없습니다.\n\n"
                "· 실제 CI-200 이면 COM 포트를 연결하세요.\n"
                "· 시험 중이면 [시뮬레이터]를 켜고 [차량 진입]을 누르세요.\n"
                "· 저울 없이 입력하려면 [중량수기입력]을 켜세요.",
            )
            return None
        if f.status == "OL" or f.weight is None:
            QMessageBox.warning(self, "과부하 (OL)", "과부하(OL) 상태에서는 계량할 수 없습니다. 차량/화물을 내린 뒤 다시 시도하세요.")
            return None
        if f.status != "ST":
            QMessageBox.warning(
                self, "중량 불안정 (US)",
                "중량이 아직 안정(ST)되지 않았습니다.\n화면의 상태 상자가 초록(중량안정)이 된 뒤 저장하세요.",
            )
            return None
        return f

    def _source_weight(self, which: str) -> Optional[tuple]:
        """계량할 중량과 단위를 돌려준다. 수기 모드면 입력 칸, 아니면 CI-200 ST 프레임."""
        if self.manual_btn.isChecked():
            edit = self.first_weight_edit if which == "first" else self.second_weight_edit
            raw = (edit.text() or "").strip()
            v = _parse_number(raw)
            if raw in ("", "--", "1회") or v is None or v < 0:
                QMessageBox.warning(
                    self, "수기 중량 입력",
                    f"{'1차' if which == 'first' else '2차'} 중량 칸에 0 이상의 숫자를 입력하세요.\n"
                    "(중량수기입력 모드가 켜져 있습니다)",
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

    # ================================================================== #
    # 1차 저장 / 2차 완료 / 1회 단발
    # ================================================================== #
    def _on_save_first(self) -> None:
        src = self._source_weight("first")
        if src is None:
            return
        weight, unit = src
        fields = self._form_fields()
        if not fields["vehicle_no"]:
            QMessageBox.warning(self, "차량번호", "차량번호를 입력하세요.")
            self.vehicle_edit.setFocus()
            return
        pct = self._loss_pct_value()
        if pct is None:
            QMessageBox.warning(self, "감량 (%)", "감량은 0~100 사이 숫자로 입력하세요.")
            self.loss_pct_edit.setFocus()
            return

        # 같은 차량이 이미 미출차 대기 중이면 2차 계량으로 이어 가도록 묻는다
        existing = self.db.find_waiting_by_vehicle(fields["vehicle_no"])
        if existing is not None:
            ans = QMessageBox.question(
                self, "미출차 기록 있음",
                f"차량 {fields['vehicle_no']} 의 미출차 기록이 이미 있습니다.\n\n"
                f"계량번호: {existing['weigh_no']}\n"
                f"1차 중량: {_fmt_compact(existing['first_weight'])} {existing['unit']} "
                f"({existing['first_time']})\n\n"
                "예(Y): 이 기록의 2차 계량으로 완료  /  아니오(N): 새로 1차 계량 저장",
                QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
                QMessageBox.StandardButton.Yes,
            )
            if ans == QMessageBox.StandardButton.Yes:
                # 2차 중량은 '2차' 칸/실시간 중량을 쓴다
                src2 = self._source_weight("second")
                if src2 is None:
                    return
                w2, unit2 = src2
                self._selected_waiting_id = int(existing["id"])
                self._current_record = existing
                self._update_sel_label(existing)
                self._complete_record(existing, w2, unit2)
                return

        rid = self.db.save_first_weighing(
            fields["vehicle_no"], float(weight),
            customer=fields["customer"], item=fields["item"],
            driver=fields["driver"], site=fields["site"], note=fields["note"],
            loss_pct=pct, unit=unit, when=self._form_datetime(),
        )
        rec = self.db.get(rid)
        self._selected_waiting_id = rid
        self._current_record = rec
        self._fill_form_from_record(rec)
        self.refresh_waiting()
        self.refresh_done()
        self._refresh_completers()
        self._sync_form()
        self.statusBar().showMessage(
            f"1차 계량 저장: {rec['weigh_no']} · {fields['vehicle_no']} · "
            f"{_fmt_compact(rec['first_weight'])} {rec['unit']} — 출차 후 [2차 (F2)]"
        )
        QMessageBox.information(
            self, "1차 계량 저장 완료",
            f"계량번호: {rec['weigh_no']}\n차량번호: {rec['vehicle_no']}\n"
            f"1차 중량: {_fmt_compact(rec['first_weight'])} {rec['unit']}\n"
            f"시각: {rec['first_time']}\n\n"
            "체류차량 표에 올라갑니다. 차량이 출차하면 체류차량 표에서 이 차량을 선택하고\n"
            "중량이 안정된 뒤 [2차 (F2)]를 누르세요.",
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

    def _on_complete_second(self) -> None:
        src = self._source_weight("second")
        if src is None:
            return
        weight, unit = src
        rec = self._find_target_waiting()
        if rec is None:
            waiting = self.db.get_waiting()
            if not waiting:
                QMessageBox.warning(
                    self, "체류차량 없음",
                    "1차 계량 후 미출차 상태인 체류차량이 없습니다.\n먼저 [1차 (F1)]로 입차 계량을 저장하세요.",
                )
            else:
                QMessageBox.warning(
                    self, "차량 선택",
                    "2차 계량할 차량을 특정할 수 없습니다.\n\n"
                    "폼에 차량번호를 정확히 입력하거나,\n"
                    "체류차량 표에서 차량을 클릭해 선택하세요.",
                )
                self.tab_bar.setCurrentIndex(TAB_MAIN)
            return
        self._selected_waiting_id = int(rec["id"])
        self._current_record = rec
        self._update_sel_label(rec)
        self._complete_record(rec, weight, unit)

    def _complete_record(self, rec: Dict[str, Any], second_weight: float, unit: str) -> None:
        """확인 대화상자를 띄우고 2차 계량을 완료한다 (감량% 반영)."""
        pct = self._loss_pct_value()
        if pct is None:
            QMessageBox.warning(self, "감량 (%)", "감량은 0~100 사이 숫자로 입력하세요.")
            self.loss_pct_edit.setFocus()
            return
        second = float(second_weight)
        rec_unit = rec.get("unit") or "kg"
        if unit and unit != rec_unit:
            try:
                second = convert_weight(second, unit, rec_unit)
            except ValueError as exc:
                QMessageBox.warning(self, "단위 오류", str(exc))
                return

        net, loss_w = calc_final_net(rec["first_weight"], second, pct)
        loss_line = (
            f"감량: {_fmt_pct(pct)}% ({_fmt_weight_trim(loss_w)} {rec_unit})\n"
            if pct > 0 else "감량: 0%\n"
        )
        text = (
            f"계량번호: {rec['weigh_no']}\n"
            f"차량번호: {rec['vehicle_no']}\n"
            f"거래처: {rec['customer'] or '-'} / 품목: {rec['item'] or '-'}\n\n"
            f"1차(입차) 중량: {_fmt_compact(rec['first_weight'])} {rec_unit}\n"
            f"2차(출차) 중량: {_fmt_compact(second)} {rec_unit}\n"
            f"{loss_line}"
            f"실중량: {_fmt_weight_trim(net)} {rec_unit}\n\n"
            "이대로 2차 계량을 완료하고 저장할까요?"
        )
        ans = QMessageBox.question(
            self, "2차 계량 완료 확인", text,
            QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
            QMessageBox.StandardButton.Yes,
        )
        if ans != QMessageBox.StandardButton.Yes:
            return

        note = self.note_edit.text().strip() or None
        updated = self.db.complete_second_weighing(
            int(rec["id"]), second, loss_pct=pct, note=note,
        )
        self._selected_waiting_id = None
        self._current_record = updated
        self._fill_form_from_record(updated)
        self.refresh_waiting()
        self.refresh_done()
        self._refresh_completers()
        self._on_report_search(silent=True)
        self._sync_form()
        self.statusBar().showMessage(
            f"2차 계량 완료: {updated['weigh_no']} · 실중량 "
            f"{_fmt_weight_trim(updated['net_weight'])} {updated['unit']}"
        )
        QMessageBox.information(
            self, "2차 계량 완료",
            f"계량번호: {updated['weigh_no']}\n"
            f"1차 {_fmt_compact(updated['first_weight'])} → 2차 {_fmt_compact(updated['second_weight'])} {updated['unit']}\n"
            f"감량 {_fmt_pct(updated.get('loss_pct'))}% ({_fmt_weight_trim(updated.get('loss_weight'))} {updated['unit']})\n"
            f"실중량: {_fmt_weight_trim(updated['net_weight'])} {updated['unit']}\n\n"
            "[전표 출력](F3)으로 계량표를 출력할 수 있습니다.",
        )

    def _on_single_shot(self) -> None:
        """1회 단발 계량: 현재 안정 중량(또는 수기 1차 중량)을 바로 단발 기록으로 저장."""
        src = self._source_weight("first")
        if src is None:
            return
        weight, unit = src
        fields = self._form_fields()
        if not fields["vehicle_no"]:
            QMessageBox.warning(self, "차량번호", "차량번호를 입력하세요.")
            self.vehicle_edit.setFocus()
            return
        pct = self._loss_pct_value()
        if pct is None:
            QMessageBox.warning(self, "감량 (%)", "감량은 0~100 사이 숫자로 입력하세요.")
            self.loss_pct_edit.setFocus()
            return
        rid = self.db.save_single_weighing(
            fields["vehicle_no"], float(weight),
            customer=fields["customer"], item=fields["item"],
            driver=fields["driver"], site=fields["site"], note=fields["note"],
            loss_pct=pct, unit=unit, when=self._form_datetime(),
        )
        rec = self.db.get(rid)
        self._selected_waiting_id = None
        self._current_record = rec
        self._fill_form_from_record(rec)
        self.refresh_waiting()
        self.refresh_done()
        self._refresh_completers()
        self._on_report_search(silent=True)
        self._sync_form()
        self.statusBar().showMessage(
            f"1회 단발 계량 저장: {rec['weigh_no']} · {rec['vehicle_no']} · "
            f"실중량 {_fmt_weight_trim(rec['net_weight'])} {rec['unit']}"
        )
        QMessageBox.information(
            self, "1회 단발 계량 저장 완료",
            f"계량번호: {rec['weigh_no']}\n차량번호: {rec['vehicle_no']}\n"
            f"단발 중량: {_fmt_compact(rec['first_weight'])} {rec['unit']}\n"
            f"감량: {_fmt_pct(rec.get('loss_pct'))}% ({_fmt_weight_trim(rec.get('loss_weight'))} {rec['unit']})\n"
            f"실중량: {_fmt_weight_trim(rec['net_weight'])} {rec['unit']}\n\n"
            "완료 내역에 바로 올라갑니다.",
        )

    # ================================================================== #
    # 체류차량 (1차 계량 · 미출차)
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
                _day(r.get("first_time")),
                _hms(r.get("first_time")),
                r.get("vehicle_no") or "",
                _fmt_weight_trim(r.get("first_weight")),
                r.get("customer") or "",
                r.get("item") or "",
                r.get("driver") or "",
            ]
            for c, v in enumerate(values):
                item = QTableWidgetItem(str(v))
                item.setData(Qt.ItemDataRole.UserRole, r["id"])
                if c == 4:
                    item.setTextAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
                if c in (0, 2):
                    item.setTextAlignment(Qt.AlignmentFlag.AlignCenter)
                if c == 3:
                    f = item.font()
                    f.setBold(True)
                    item.setFont(f)
                if c == 2 and r.get("first_time"):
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
        """우상단 현황 3단 박스(체류차량 수 / 금일 계량수 / 금일 계량 총량) + 상태바 체류 데이터."""
        waiting_n = self.db.count_waiting()
        today = datetime.now().strftime("%Y-%m-%d")
        today_rows = self.db.search_done(date_from=today, date_to=today)
        net_sum = sum(float(r.get("net_weight") or 0) for r in today_rows)
        self.mini_waiting.setText(f"{waiting_n}건")
        self.mini_done.setText(f"{len(today_rows)}건")
        self.mini_net.setText(f"{_fmt_weight_trim(round(net_sum, 3))} kg")
        if hasattr(self, "status_waiting"):
            self.status_waiting.setText(f"체류 데이터 {waiting_n}건")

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
        self._sync_form()
        self.statusBar().showMessage(
            f"{rec['weigh_no']} · {rec['vehicle_no']} 선택 — 중량이 안정(ST)되면 [2차 완료 (F2)]"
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
        dlg = _EditDialog(rec, self)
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
    # 완료 내역 (메인 화면 우측 하단)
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
            for c, v in enumerate(values):
                item = QTableWidgetItem(str(v))
                item.setData(Qt.ItemDataRole.UserRole, r["id"])
                if c in (4, 6, 7):
                    item.setTextAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
                if c in (0, 3, 5):
                    item.setTextAlignment(Qt.AlignmentFlag.AlignCenter)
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
        dlg = _EditDialog(rec, self)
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
        self.statusBar().showMessage(f"차량정보 수정 저장: {updated['weigh_no']} · 실중량 {_fmt_weight_trim(updated['net_weight'])} {updated['unit']}", 5000)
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
            self.summary_label.setText(
                f"완료 {totals['count']}건  ·  실중량 합계 {_fmt_weight_trim(totals['net_weight'])} kg"
                f"  ({date_from} ~ {date_to})"
            )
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
            QMessageBox.information(self, "엑셀 내보내기", "내보낼 완료 기록이 없습니다. 먼저 [조회] 또는 [검색]을 누르세요.")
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
        return self.print_format_combo.currentData() or "A4"

    def _build_ticket(self, rec: Dict[str, Any]) -> tuple[str, str]:
        fmt = self._current_print_format()
        html = exporter.build_ticket_html(rec, self.db.get_settings(), fmt)
        return html, fmt

    def _on_print_format_changed(self, _idx: int) -> None:
        fmt = self.print_format_combo.currentData() or "A4"
        self.db.set_setting("print_format", fmt)
        i = self.set_print_format.findData(fmt)
        if i >= 0:
            self.set_print_format.blockSignals(True)
            self.set_print_format.setCurrentIndex(i)
            self.set_print_format.blockSignals(False)
        self.statusBar().showMessage(
            f"인쇄 양식을 {'80mm 영수증' if fmt == '80mm' else 'A4 보고서'} 양식으로 바꿨습니다.", 3000
        )

    def _require_current_record(self) -> Optional[Dict[str, Any]]:
        rec = self._current_record
        if rec is None:
            QMessageBox.information(
                self, "전표 출력",
                "출력할 기록이 없습니다.\n\n계량을 저장하거나, 체류차량 표 / 완료 내역 표에서 "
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
        self.statusBar().showMessage(f"계량표 미리보기 — {rec['weigh_no']} ({fmt})", 5000)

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
        tag = "80mm" if fmt == "80mm" else "A4"
        default_name = f"계량표_{rec['weigh_no']}_{tag}.pdf"
        path, _ = QFileDialog.getSaveFileName(
            self, "계량표 PDF 저장", os.path.join(self._downloads_dir(), default_name),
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
        QMessageBox.information(self, "PDF 저장 완료", f"계량표 PDF 를 저장했습니다.\n\n{path}")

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
            self.set_address.setText(st.get("address", ""))
            i = self.set_unit.findData(st.get("unit", "kg"))
            self.set_unit.setCurrentIndex(i if i >= 0 else 0)
            self._refresh_ports()
            self.set_port.setCurrentText(st.get("com_port", "COM1"))
            i = self.set_baud.findData(int(float(st.get("baudrate", "9600"))))
            self.set_baud.setCurrentIndex(i if i >= 0 else 0)
            i = self.set_print_format.findData(st.get("print_format", "A4"))
            self.set_print_format.setCurrentIndex(i if i >= 0 else 0)
            self.set_prefix.setText(st.get("weigh_prefix", "W"))
            self.set_ticket_note.setText(st.get("ticket_note", ""))

            fmt = st.get("print_format", "A4")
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
            "address": self.set_address.text().strip(),
            "unit": self.set_unit.currentData() or "kg",
            "com_port": self.set_port.currentText().strip() or "COM1",
            "baudrate": str(baud),
            "print_format": self.set_print_format.currentData() or "A4",
            "weigh_prefix": (self.set_prefix.text().strip() or "W"),
            "ticket_note": self.set_ticket_note.text().strip(),
        }
        old_unit = self.db.get_setting("unit")
        self.db.set_settings(values)
        self._apply_title()
        self._refresh_ports()
        fmt = values["print_format"]
        i = self.print_format_combo.findData(fmt)
        self.print_format_combo.blockSignals(True)
        self.print_format_combo.setCurrentIndex(i if i >= 0 else 0)
        self.print_format_combo.blockSignals(False)
        if old_unit != values["unit"]:
            self.statusBar().showMessage(
                f"기본 계량 단위가 {values['unit']} 로 바뀌었습니다. "
                "새 계량부터 적용됩니다 (이전 기록은 저장 당시 단위 유지).", 6000,
            )
        else:
            self.statusBar().showMessage("환경설정을 저장했습니다.", 4000)
        self._sync_form()
        QMessageBox.information(self, "설정 저장", "환경설정을 저장했습니다.")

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


__all__ = ["MainWindow", "WAITING_HEADERS", "DONE_HEADERS"]
