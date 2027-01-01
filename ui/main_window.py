# -*- coding: utf-8 -*-
"""CI-200 차량 계근(계근대) 프로그램 메인 창 — 「계량 관리 V8.0」.

사용자가 보낸 화면 사진(계량 관리 V8.0)과 같은 배치
------------------------------------------------------
- 창 제목: 계량 관리 V8.0 / 고전 윈도우 회색 테마
- 메뉴: 파일(F) · 기초자료(I) · 계량 현황(T)
- 좌측 34% 상단: 「1차 계량」 표 — 일자 | 시간1 | 차량 번호 | 중량 | 승원
- 좌측 34% 하단: 「계량 완료」 표 — 시간2 | 순번 | 차량번호 | 1차중량 | 2차중량 | 실중량
- 우측 상단: 1차 중량 / 2차 중량 / 실 중량 3단 큰 숫자 판 (파란 라벨 + 크림색 상자 + KG)
- 우측 중단: 2열 컴팩트 입력 폼
    일자 · 1차 시간 · 2차 시간
    차량 번호(분홍) / 운전자      소속 회사(분홍) / 순번
    품명(분홍) / 단가(show_price)  거래처(분홍) / 금액(show_price)
    감량(kg) · 담당자 / 탑승 인원
    비고 / 입/출구분 · 계량(F8)
- 우측 하단 버튼 2줄
    1차(F5) 2차(F6) 1회(F7) 취소(F4) 수동
    배차선택 2차->1차 1차삭제 차량등록 전표(P)
- 맨 아래 검정 LED 판: 노란 「중량」 + 빨간 7세그먼트 실시간 중량 + 시계/안정등/트럭

계량 흐름
---------
1차 계량 : [1차(F5)] → 차량 번호·소품·거래처(분홍) 입력 → [계량(F8)] → 「1차 계량」 표에 대기 등록
2차 계량 : 「1차 계량」 표에서 차량 클릭(또는 [2차(F6)]) → 출차 중량 확인 → [계량(F8)]
           → 「계량 완료」 표에 등록 + 계량증명서 자동 출력(auto_print)
1회 계량 : [1회(F7)] → 한 번 잰 중량을 그대로 실중량으로 완료 + 자동 출력
수동      : [수동] 토글 → 1차/2차 중량 칸에 직접 숫자 입력

단가·금액은 환경설정 show_price 가 '1' 일 때만 폼·표·계량증명서·엑셀에 보인다(기본 '0' 숨김).
"""

from __future__ import annotations

import os
import queue
from datetime import datetime
from typing import Any, Dict, List, Optional

from PySide6.QtCore import QDate, QEvent, QObject, Qt, QTimer, QStringListModel
from PySide6.QtGui import QAction, QKeySequence, QShortcut
from PySide6.QtWidgets import (
    QAbstractItemView, QCheckBox, QComboBox, QCompleter, QDateEdit, QDialog,
    QDialogButtonBox, QFileDialog, QFormLayout, QFrame, QGridLayout, QGroupBox,
    QHBoxLayout, QHeaderView, QLabel, QLineEdit, QMainWindow, QMessageBox,
    QPlainTextEdit, QPushButton, QTableWidget, QTableWidgetItem, QVBoxLayout,
    QWidget,
)

import exporter
from ci200_protocol import BAUDRATE_TABLE, CI200Frame, SerialReader
from database import (
    STATUS_DONE, STATUS_WAITING, Database, calc_net_weight, convert_weight,
)
from simulator import Simulator
from ui.style import STYLE
from ui.weight_panel import (
    CommBar, LedWeightBar, WeightBar, format_led_weight,
)

# 계량 모드
MODE_FIRST = "first"      # 1차 대기
MODE_SECOND = "second"    # 2차 대기
MODE_SINGLE = "single"    # 1회 계량
MODE_TEXT = {
    MODE_FIRST: "1차 대기",
    MODE_SECOND: "2차 대기",
    MODE_SINGLE: "1회 계량",
}

# 좌측 상단 「1차 계량」 표 머리글 (사진 그대로)
WAITING_HEADERS = ["일자", "시간1", "차량 번호", "중량", "승원"]
# 좌측 하단 「계량 완료」 표 머리글 (사진 그대로)
DONE_HEADERS = ["시간2", "순번", "차량번호", "1차중량", "2차중량", "실중량"]
PRICE_HEADERS = ["단가", "금액"]

PRINT_FORMAT_LABELS = {
    "A4_3": "A4 3연식(가로)",
    "80mm": "80mm 영수증",
    "A4": "A4 1매(세로)",
}

DIRECTIONS = ["입고", "출고"]


def done_headers(show_price: bool) -> List[str]:
    """완료 표·보고서 표 머리글 (show_price=ON 이면 단가·금액 열 포함)."""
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


def _parse_int(text: str, default: int = 0) -> int:
    t = (text or "").strip().replace(",", "")
    if t == "":
        return default
    try:
        return int(float(t))
    except ValueError:
        return default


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


def _seq_of(rec: Dict[str, Any]) -> int:
    try:
        if int(rec.get("seq_no") or 0) > 0:
            return int(rec["seq_no"])
    except (TypeError, ValueError):
        pass
    try:
        return int(str(rec.get("weigh_no") or "").rsplit("-", 1)[1])
    except (ValueError, IndexError):
        return 0


# =========================================================================== #
# 완료 기록 수정 대화상자 (완료 표 행 더블클릭)
# =========================================================================== #
class _EditDialog(QDialog):
    """완료 기록 계량 수정 대화상자 (차량·회사·거래처·품목·운전자·담당자·탑승·감량(kg)·중량·단가)."""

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
        self.company = QLineEdit(rec.get("company_affil") or "")
        self.customer = QLineEdit(rec.get("customer") or "")
        self.item = QLineEdit(rec.get("item") or "")
        self.driver = QLineEdit(rec.get("driver") or "")
        self.manager = QLineEdit(rec.get("manager") or "")
        self.passengers = QLineEdit(str(int(rec.get("passengers") or 0)))
        self.direction = QComboBox()
        self.direction.addItems(DIRECTIONS)
        d = rec.get("direction") or "입고"
        self.direction.setCurrentText(d if d in DIRECTIONS else "입고")
        self.site = QLineEdit(rec.get("site") or "")
        self.note = QLineEdit(rec.get("note") or "")
        loss_kg = rec.get("loss_kg") or rec.get("loss_weight") or 0
        self.loss_kg = QLineEdit(_fmt_weight_trim(loss_kg) if loss_kg else "0")
        self.loss_kg.setToolTip("감량(kg) — |1차-2차| 에서 뺄 무게")
        self.w1 = QLineEdit(_fmt_weight_trim(rec.get("first_weight") or 0))
        w2_val = 0.0 if (self._single or self._waiting) else (rec.get("second_weight") or 0)
        self.w2 = QLineEdit(_fmt_weight_trim(w2_val))
        self.unit_price = QLineEdit(_fmt_weight_trim(rec.get("unit_price") or 0))
        if self._single or self._waiting:
            self.w2.setReadOnly(True)
        self.w1.setToolTip("1차(공차) 중량")
        self.w2.setToolTip("2차(영차) 중량")
        self.unit_price.setToolTip("단가 (원) — 실중량 x 단가로 금액을 다시 계산합니다")

        form.addRow("차량번호", self.vehicle)
        form.addRow("소속 회사", self.company)
        form.addRow("품목", self.item)
        form.addRow("거래처", self.customer)
        form.addRow("운전자", self.driver)
        form.addRow("담당자", self.manager)
        form.addRow("탑승 인원", self.passengers)
        form.addRow("입/출구분", self.direction)
        form.addRow("1차 중량", self.w1)
        form.addRow("2차 중량", self.w2)
        form.addRow("감량(kg)", self.loss_kg)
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
        loss = _parse_number(self.loss_kg.text())
        price = _parse_number(self.unit_price.text()) if self._show_price else 0.0
        passengers = _parse_int(self.passengers.text(), 0)
        if w1 is None or w1 < 0 or w2 is None or w2 < 0:
            return None
        if loss is None or loss < 0 or price is None or price < 0:
            return None
        if not self.vehicle.text().strip():
            return None
        out = {
            "vehicle_no": self.vehicle.text().strip(),
            "company_affil": self.company.text().strip(),
            "customer": self.customer.text().strip(),
            "item": self.item.text().strip(),
            "driver": self.driver.text().strip(),
            "manager": self.manager.text().strip(),
            "passengers": int(passengers or 0),
            "direction": self.direction.currentText(),
            "site": self.site.text().strip(),
            "note": self.note.text().strip(),
            "loss_kg": float(loss),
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
                "1차/2차 중량과 감량(kg)을 0 이상의 숫자로 입력하세요.",
            )
            return
        super().accept()


# =========================================================================== #
# 차량등록 대화상자 (기초자료 → 차량등록...)
# =========================================================================== #
class _VehicleDialog(QDialog):
    """차량 기본정보 등록·조회 — 차량번호·소속회사·거래처·품명·운전자·공차중량."""

    VEH_HEADERS = ["차량번호", "소속회사", "거래처", "품명", "운전자", "탑승인원", "입/출구분", "공차중량"]

    def __init__(self, db: Database, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.db = db
        self.setWindowTitle("차량등록")
        self.resize(780, 560)

        root = QVBoxLayout(self)
        root.setContentsMargins(8, 8, 8, 8)
        root.setSpacing(6)

        top = QHBoxLayout()
        self.search_edit = QLineEdit()
        self.search_edit.setPlaceholderText("차량번호 · 회사 · 거래처 · 품명 · 운전자 검색")
        self.search_edit.textChanged.connect(lambda _t: self.refresh())
        top.addWidget(QLabel("검색"))
        top.addWidget(self.search_edit, 1)
        root.addLayout(top)

        self.table = QTableWidget(0, len(self.VEH_HEADERS))
        self.table.setObjectName("classicTable")
        self.table.setHorizontalHeaderLabels(self.VEH_HEADERS)
        self._setup_table(self.table)
        hh = self.table.horizontalHeader()
        for i in range(len(self.VEH_HEADERS)):
            hh.setSectionResizeMode(i, QHeaderView.ResizeMode.ResizeToContents)
        hh.setSectionResizeMode(1, QHeaderView.ResizeMode.Stretch)
        hh.setSectionResizeMode(2, QHeaderView.ResizeMode.Stretch)
        self.table.cellClicked.connect(self._on_row_clicked)
        root.addWidget(self.table, 1)

        box = QGroupBox("차량 정보")
        g = QGridLayout(box)
        g.setHorizontalSpacing(6)
        g.setVerticalSpacing(5)
        self.plate_edit = QLineEdit()
        self.company_edit = QLineEdit()
        self.customer_edit = QLineEdit()
        self.item_edit = QLineEdit()
        self.driver_edit = QLineEdit()
        self.manager_edit = QLineEdit()
        self.tare_edit = QLineEdit("0")
        self.passengers_edit = QLineEdit("0")
        self.direction_combo = QComboBox()
        self.direction_combo.addItems(DIRECTIONS)
        self.note_edit = QLineEdit()

        fields = [
            ("차량번호", self.plate_edit, "소속회사", self.company_edit),
            ("거래처", self.customer_edit, "품명", self.item_edit),
            ("운전자", self.driver_edit, "담당자", self.manager_edit),
            ("공차중량(kg)", self.tare_edit, "탑승 인원", self.passengers_edit),
            ("입/출구분", self.direction_combo, "비고", self.note_edit),
        ]
        for r, (l1, w1, l2, w2) in enumerate(fields):
            g.addWidget(QLabel(l1), r, 0)
            g.addWidget(w1, r, 1)
            g.addWidget(QLabel(l2), r, 2)
            g.addWidget(w2, r, 3)
        g.setColumnStretch(1, 1)
        g.setColumnStretch(3, 1)
        root.addWidget(box)

        btns = QHBoxLayout()
        self.save_btn = QPushButton("저장")
        self.delete_btn = QPushButton("삭제")
        self.clear_btn = QPushButton("새로 입력")
        self.close_btn = QPushButton("닫기")
        self.msg_label = QLabel("")
        btns.addWidget(self.save_btn)
        btns.addWidget(self.delete_btn)
        btns.addWidget(self.clear_btn)
        btns.addWidget(self.msg_label, 1)
        btns.addWidget(self.close_btn)
        root.addLayout(btns)

        self.save_btn.clicked.connect(self._on_save)
        self.delete_btn.clicked.connect(self._on_delete)
        self.clear_btn.clicked.connect(self._clear_form)
        self.close_btn.clicked.connect(self.accept)
        self._vehicles: List[Dict[str, Any]] = []
        self.refresh()

    @staticmethod
    def _setup_table(table: QTableWidget) -> None:
        table.verticalHeader().setVisible(False)
        table.setEditTriggers(QAbstractItemView.EditTrigger.NoEditTriggers)
        table.setSelectionBehavior(QAbstractItemView.SelectionBehavior.SelectRows)
        table.setSelectionMode(QAbstractItemView.SelectionMode.SingleSelection)
        table.verticalHeader().setDefaultSectionSize(22)

    def refresh(self) -> None:
        kw = self.search_edit.text().strip() if hasattr(self, "search_edit") else ""
        self._vehicles = self.db.list_vehicles(kw)
        t = self.table
        t.blockSignals(True)
        t.setRowCount(0)
        for r in self._vehicles:
            i = t.rowCount()
            t.insertRow(i)
            vals = [
                r["plate"], r.get("company_affil") or "", r.get("customer") or "",
                r.get("item") or "", r.get("driver") or "",
                str(int(r.get("passengers") or 0)),
                r.get("direction") or "입고",
                _fmt_weight_trim(r.get("tare_weight") or 0),
            ]
            for c, v in enumerate(vals):
                it = QTableWidgetItem(str(v))
                if c == 0:
                    f = it.font()
                    f.setBold(True)
                    it.setFont(f)
                t.setItem(i, c, it)
        t.blockSignals(False)

    def _on_row_clicked(self, row: int, _col: int) -> None:
        if 0 <= row < len(self._vehicles):
            self._fill(self._vehicles[row])

    def _fill(self, v: Dict[str, Any]) -> None:
        self.plate_edit.setText(v.get("plate") or "")
        self.company_edit.setText(v.get("company_affil") or "")
        self.customer_edit.setText(v.get("customer") or "")
        self.item_edit.setText(v.get("item") or "")
        self.driver_edit.setText(v.get("driver") or "")
        self.manager_edit.setText(v.get("manager") or "")
        self.tare_edit.setText(_fmt_weight_trim(v.get("tare_weight") or 0))
        self.passengers_edit.setText(str(int(v.get("passengers") or 0)))
        d = v.get("direction") or "입고"
        self.direction_combo.setCurrentText(d if d in DIRECTIONS else "입고")
        self.note_edit.setText(v.get("note") or "")

    def _clear_form(self) -> None:
        for e in (self.plate_edit, self.company_edit, self.customer_edit, self.item_edit,
                  self.driver_edit, self.manager_edit, self.note_edit):
            e.clear()
        self.tare_edit.setText("0")
        self.passengers_edit.setText("0")
        self.direction_combo.setCurrentText("입고")
        self.msg_label.setText("")
        self.table.clearSelection()

    def _on_save(self) -> None:
        plate = self.plate_edit.text().strip()
        if not plate:
            QMessageBox.warning(self, "차량번호", "차량번호를 입력하세요.")
            self.plate_edit.setFocus()
            return
        tare = _parse_number(self.tare_edit.text())
        if tare is None or tare < 0:
            QMessageBox.warning(self, "공차중량", "공차중량은 0 이상의 숫자로 입력하세요.")
            return
        self.db.save_vehicle(
            plate,
            company_affil=self.company_edit.text().strip(),
            customer=self.customer_edit.text().strip(),
            item=self.item_edit.text().strip(),
            driver=self.driver_edit.text().strip(),
            manager=self.manager_edit.text().strip(),
            tare_weight=float(tare),
            passengers=_parse_int(self.passengers_edit.text(), 0),
            direction=self.direction_combo.currentText(),
            note=self.note_edit.text().strip(),
        )
        self.refresh()
        self.msg_label.setText(f"저장됨: {plate}")

    def _on_delete(self) -> None:
        plate = self.plate_edit.text().strip()
        if not plate:
            QMessageBox.information(self, "차량등록", "삭제할 차량을 표에서 먼저 선택하세요.")
            return
        ans = QMessageBox.question(
            self, "차량 삭제",
            f"등록 차량 {plate} 을(를) 삭제할까요?",
            QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
            QMessageBox.StandardButton.No,
        )
        if ans != QMessageBox.StandardButton.Yes:
            return
        self.db.delete_vehicle(plate)
        self.refresh()
        self.msg_label.setText(f"삭제됨: {plate}")


# =========================================================================== #
# 배차선택 대화상자 (등록 차량 / 1차 대기 차량 고르기)
# =========================================================================== #
class _DispatchDialog(QDialog):
    """배차선택 — 등록 차량(기초자료) 또는 1차 계량 대기 차량을 골라 폼에 채운다."""

    VEH_HEADERS = ["차량번호", "소속회사", "거래처", "품명", "운전자", "공차중량", "탑승인원", "입/출구분"]
    WAIT_HEADERS = ["일자", "시간1", "차량번호", "중량", "승원"]

    def __init__(self, db: Database, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.db = db
        self.result_kind: Optional[str] = None      # "vehicle" | "waiting"
        self.result_value: Any = None
        self.setWindowTitle("배차선택")
        self.resize(820, 600)

        root = QVBoxLayout(self)
        root.setContentsMargins(8, 8, 8, 8)
        root.setSpacing(5)

        top = QHBoxLayout()
        self.filter_edit = QLineEdit()
        self.filter_edit.setPlaceholderText("차량번호 검색")
        self.filter_edit.textChanged.connect(lambda _t: self.refresh())
        top.addWidget(QLabel("검색"))
        top.addWidget(self.filter_edit, 1)
        root.addLayout(top)

        root.addWidget(QLabel("등록 차량 (기초자료 → 차량등록)"))
        self.vehicle_table = QTableWidget(0, len(self.VEH_HEADERS))
        self.vehicle_table.setObjectName("classicTable")
        self.vehicle_table.setHorizontalHeaderLabels(self.VEH_HEADERS)
        self._setup_table(self.vehicle_table)
        self.vehicle_table.cellDoubleClicked.connect(self._on_vehicle_double)
        root.addWidget(self.vehicle_table, 1)

        root.addWidget(QLabel("1차 계량 대기 차량"))
        self.waiting_table = QTableWidget(0, len(self.WAIT_HEADERS))
        self.waiting_table.setObjectName("classicTable")
        self.waiting_table.setHorizontalHeaderLabels(self.WAIT_HEADERS)
        self._setup_table(self.waiting_table)
        self.waiting_table.cellDoubleClicked.connect(self._on_waiting_double)
        root.addWidget(self.waiting_table, 1)

        btns = QHBoxLayout()
        self.ok_btn = QPushButton("선택")
        self.close_btn = QPushButton("닫기")
        self.msg_label = QLabel("차량을 두 번 누르거나 골라서 [선택]을 누르세요.")
        btns.addWidget(self.ok_btn)
        btns.addWidget(self.msg_label, 1)
        btns.addWidget(self.close_btn)
        root.addLayout(btns)
        self.ok_btn.clicked.connect(self._on_ok)
        self.close_btn.clicked.connect(self.reject)
        self._vehicles: List[Dict[str, Any]] = []
        self._waiting: List[Dict[str, Any]] = []
        self.refresh()

    @staticmethod
    def _setup_table(table: QTableWidget) -> None:
        table.verticalHeader().setVisible(False)
        table.setEditTriggers(QAbstractItemView.EditTrigger.NoEditTriggers)
        table.setSelectionBehavior(QAbstractItemView.SelectionBehavior.SelectRows)
        table.setSelectionMode(QAbstractItemView.SelectionMode.SingleSelection)
        table.verticalHeader().setDefaultSectionSize(22)

    def refresh(self) -> None:
        kw = self.filter_edit.text().strip() if hasattr(self, "filter_edit") else ""
        self._vehicles = self.db.list_vehicles(kw)
        vt = self.vehicle_table
        vt.blockSignals(True)
        vt.setRowCount(0)
        for v in self._vehicles:
            i = vt.rowCount()
            vt.insertRow(i)
            vals = [
                v["plate"], v.get("company_affil") or "", v.get("customer") or "",
                v.get("item") or "", v.get("driver") or "",
                _fmt_weight_trim(v.get("tare_weight") or 0),
                str(int(v.get("passengers") or 0)), v.get("direction") or "입고",
            ]
            for c, val in enumerate(vals):
                vt.setItem(i, c, QTableWidgetItem(str(val)))
        vt.blockSignals(False)

        rows = self.db.get_waiting()
        if kw:
            rows = [r for r in rows if kw.lower() in (r.get("vehicle_no") or "").lower()]
        self._waiting = rows
        wt = self.waiting_table
        wt.blockSignals(True)
        wt.setRowCount(0)
        for r in rows:
            i = wt.rowCount()
            wt.insertRow(i)
            vals = [
                _day(r.get("first_time")), _hms(r.get("first_time")),
                r.get("vehicle_no") or "", _fmt_weight_trim(r.get("first_weight")),
                str(int(r.get("passengers") or 0)),
            ]
            for c, val in enumerate(vals):
                wt.setItem(i, c, QTableWidgetItem(str(val)))
        wt.blockSignals(False)

    def _on_vehicle_double(self, row: int, _col: int) -> None:
        if 0 <= row < len(self._vehicles):
            self.result_kind = "vehicle"
            self.result_value = dict(self._vehicles[row])
            self.accept()

    def _on_waiting_double(self, row: int, _col: int) -> None:
        if 0 <= row < len(self._waiting):
            self.result_kind = "waiting"
            self.result_value = int(self._waiting[row]["id"])
            self.accept()

    def _on_ok(self) -> None:
        vs = self.vehicle_table.selectionModel().selectedRows() if self.vehicle_table.selectionModel() else []
        ws = self.waiting_table.selectionModel().selectedRows() if self.waiting_table.selectionModel() else []
        if vs:
            row = vs[0].row()
            self.result_kind = "vehicle"
            self.result_value = dict(self._vehicles[row])
            self.accept()
            return
        if ws:
            row = ws[0].row()
            self.result_kind = "waiting"
            self.result_value = int(self._waiting[row]["id"])
            self.accept()
            return
        self.msg_label.setText("먼저 차량을 선택하세요.")
        QMessageBox.information(self, "배차선택", "차량을 먼저 선택하세요.")


# =========================================================================== #
# 메인 창
# =========================================================================== #
class _VehiclePopupFilter(QObject):
    """차량 번호 칸을 클릭하거나 포커스를 받으면 저장 차량번호 드롭다운을 바로 연다."""

    def __init__(self, window: "MainWindow"):
        super().__init__(window)
        self._window = window

    def eventFilter(self, obj, event):  # noqa: N802 (Qt 이름)
        if obj is not self._window.vehicle_edit:
            return False
        et = event.type()
        if et == QEvent.Type.FocusIn:
            # 팝업이 닫히며 포커스가 돌아올 때(PopupFocusReason)는 다시 열지 않는다
            if event.reason() == Qt.FocusReason.PopupFocusReason:
                return False
        elif et != QEvent.Type.MouseButtonPress:
            return False
        if getattr(self._window, "vehicle_popup_enabled", True):
            # 클릭/포커스 처리가 끝난 뒤에 팝업을 연다 (이벤트 루프 한 바퀴 후)
            QTimer.singleShot(0, self._window._show_vehicle_popup)
        return False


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
        self._syncing = False
        self.status_message = ""
        self.mode = MODE_FIRST
        self.show_price = self._bool_setting("show_price", False)
        self.auto_print = self._bool_setting("auto_print", True)
        self.allow_unstable = self._bool_setting("allow_unstable", True)
        self.vehicle_popup_enabled = self._bool_setting("vehicle_popup_enabled", True)
        self._last_source_unstable = False
        self._shortcuts: List[QShortcut] = []

        # 사진과 같은 창 제목
        self.setWindowTitle("계량 관리 V8.0")
        self.resize(1280, 760)
        self.setMinimumSize(1080, 660)
        self.setStyleSheet(STYLE)

        self._build_ui()
        self._build_dialogs()
        self._setup_vehicle_popup()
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
        self.led_bar.set_mode("CI-200")
        self._notify("준비 완료 — 계량 관리 V8.0", 4000)

        # 프레임 수신 폴링 타이머 (시리얼 스레드 / 시뮬레이터 -> GUI 스레드)
        self._timer = QTimer(self)
        self._timer.setInterval(50)
        self._timer.timeout.connect(self._on_tick)
        self._timer.start()

        # LED 판 시계 (1초마다)
        self._clock_timer = QTimer(self)
        self._clock_timer.setInterval(1000)
        self._clock_timer.timeout.connect(self._update_clock)
        self._clock_timer.start()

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
        self.allow_unstable = self._bool_setting("allow_unstable", True)
        self.vehicle_popup_enabled = self._bool_setting("vehicle_popup_enabled", True)

    def _notify(self, message: str, ms: int = 5000) -> None:
        """하단 상태바 대신 최근 메시지를 보관한다 (사진에 상태바가 없음)."""
        self.status_message = message
        self.last_status_message = message

    # ================================================================== #
    # UI 구성
    # ================================================================== #
    def _build_ui(self) -> None:
        self._build_menu()
        central = QWidget()
        self.setCentralWidget(central)
        root = QVBoxLayout(central)
        root.setContentsMargins(2, 2, 2, 0)
        root.setSpacing(2)

        self.main_page = self._build_main_page()
        root.addWidget(self.main_page, 1)

        self.led_bar = LedWeightBar()
        root.addWidget(self.led_bar, 0)

    # ------------------------------------------------------------------ #
    def _build_menu(self) -> None:
        mb = self.menuBar()
        mb.setNativeMenuBar(False)

        self.menu_file = mb.addMenu("파일(&F)")
        self.act_comm = QAction("통신 설정 / 연결...", self)
        self.act_settings = QAction("환경설정...", self)
        self.act_sim = QAction("시뮬레이터 켜기/끄기", self)
        self.act_sim.setCheckable(True)
        self.act_exit = QAction("종료", self)
        self.act_exit.setShortcut(QKeySequence("Alt+F4"))
        self.menu_file.addAction(self.act_comm)
        self.menu_file.addAction(self.act_settings)
        self.menu_file.addSeparator()
        self.menu_file.addAction(self.act_sim)
        self.menu_file.addSeparator()
        self.menu_file.addAction(self.act_exit)

        self.menu_base = mb.addMenu("기초자료(&I)")
        self.act_vehicle = QAction("차량등록...", self)
        self.menu_base.addAction(self.act_vehicle)

        self.menu_status = mb.addMenu("계량 현황(&T)")
        self.act_report = QAction("보고서 / 기간조회 / 엑셀...", self)
        self.act_slip_preview = QAction("계근표 미리보기 / PDF", self)
        self.act_slip_pdf = QAction("계근표 PDF로 저장...", self)
        self.menu_status.addAction(self.act_report)
        self.menu_status.addSeparator()
        self.menu_status.addAction(self.act_slip_preview)
        self.menu_status.addAction(self.act_slip_pdf)

    # ------------------------------------------------------------------ #
    def _build_main_page(self) -> QWidget:
        page = QWidget()
        lay = QHBoxLayout(page)
        lay.setContentsMargins(4, 4, 4, 4)
        lay.setSpacing(4)

        # ---- 좌측 34%: 「1차 계량」 (상단 ~26%) / 「계량 완료」 (하단 ~74%) ----
        left = QWidget()
        self.left_panel = left
        lv = QVBoxLayout(left)
        lv.setContentsMargins(0, 0, 0, 0)
        lv.setSpacing(4)

        top_pane = QWidget()
        tv = QVBoxLayout(top_pane)
        tv.setContentsMargins(0, 0, 0, 0)
        tv.setSpacing(1)
        self.waiting_header = QLabel("1차 계량")
        self.waiting_header.setObjectName("paneHeader")
        self.waiting_header.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.waiting_header.setFixedHeight(26)
        tv.addWidget(self.waiting_header)

        self.waiting_table = QTableWidget(0, len(WAITING_HEADERS))
        self.waiting_table.setObjectName("classicTable")
        self.waiting_table.setHorizontalHeaderLabels(WAITING_HEADERS)
        self._setup_classic_table(self.waiting_table)
        wh = self.waiting_table.horizontalHeader()
        for i in range(len(WAITING_HEADERS)):
            wh.setSectionResizeMode(i, QHeaderView.ResizeMode.Fixed)
        wh.setSectionResizeMode(2, QHeaderView.ResizeMode.Stretch)   # 차량 번호
        self.waiting_table.setColumnWidth(0, 80)   # 일자
        self.waiting_table.setColumnWidth(1, 66)   # 시간1
        self.waiting_table.setColumnWidth(3, 72)   # 중량
        self.waiting_table.setColumnWidth(4, 44)   # 승원
        tv.addWidget(self.waiting_table, 1)
        lv.addWidget(top_pane, 26)

        bottom_pane = QWidget()
        bv = QVBoxLayout(bottom_pane)
        bv.setContentsMargins(0, 0, 0, 0)
        bv.setSpacing(1)
        self.done_header = QLabel("계량 완료")
        self.done_header.setObjectName("paneHeader")
        self.done_header.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.done_header.setFixedHeight(26)
        bv.addWidget(self.done_header)

        self.done_table = QTableWidget(0, len(DONE_HEADERS))
        self.done_table.setObjectName("classicTable")
        self.done_table.setHorizontalHeaderLabels(DONE_HEADERS)
        self._setup_classic_table(self.done_table)
        self._configure_done_table(self.done_table)
        bv.addWidget(self.done_table, 1)
        lv.addWidget(bottom_pane, 74)

        lay.addWidget(left, 34)

        # ---- 우측 66% ----
        right = QWidget()
        self.right_panel = right
        rv = QVBoxLayout(right)
        rv.setContentsMargins(0, 0, 0, 0)
        rv.setSpacing(4)

        top_row = QHBoxLayout()
        top_row.setContentsMargins(0, 0, 0, 0)
        top_row.setSpacing(0)

        content = QWidget()
        self.right_content = content
        cv = QVBoxLayout(content)
        cv.setContentsMargins(0, 0, 0, 0)
        cv.setSpacing(6)
        cv.addWidget(self._build_weight_panel(), 0)
        cv.addWidget(self._build_form_panel(), 0)

        top_row.addWidget(content, 48)
        top_row.addStretch(52)
        rv.addLayout(top_row, 0)
        rv.addStretch(1)

        rv.addWidget(self._build_button_panel(), 0)

        lay.addWidget(right, 66)
        return page

    # ------------------------------------------------------------------ #
    def _build_weight_panel(self) -> QFrame:
        panel = QFrame()
        panel.setObjectName("weightPanel")
        v = QVBoxLayout(panel)
        v.setContentsMargins(5, 5, 5, 5)
        v.setSpacing(4)

        self.weight_first_bar = WeightBar("1차 중량")
        self.weight_second_bar = WeightBar("2차 중량")
        self.weight_net_bar = WeightBar("실 중량", editable=False)
        self.weight_net_bar.weight_edit.setReadOnly(True)
        for bar in (self.weight_first_bar, self.weight_second_bar, self.weight_net_bar):
            v.addWidget(bar)

        self.first_weight_edit = self.weight_first_bar.weight_edit
        self.second_weight_edit = self.weight_second_bar.weight_edit
        self.net_value_edit = self.weight_net_bar.weight_edit
        self.net_label = self.net_value_edit          # 이전 이름 호환
        self.first_unit_label = self.weight_first_bar.unit_label
        self.second_unit_label = self.weight_second_bar.unit_label
        self.net_unit_label = self.weight_net_bar.unit_label
        return panel

    # ------------------------------------------------------------------ #
    @staticmethod
    def _form_label(text: str, small: bool = False) -> QLabel:
        q = QLabel(text)
        q.setObjectName("fieldLabelSmall" if small else "fieldLabel")
        q.setAlignment(Qt.AlignmentFlag.AlignCenter)
        return q

    def _build_form_panel(self) -> QFrame:
        panel = QFrame()
        panel.setObjectName("formPanel")
        outer = QVBoxLayout(panel)
        outer.setContentsMargins(6, 5, 6, 6)
        outer.setSpacing(4)

        # ---- 첫 줄: 일자 · 1차 시간 · 2차 시간 ------------------------------
        row0 = QHBoxLayout()
        row0.setContentsMargins(0, 0, 0, 0)
        row0.setSpacing(3)
        lbl_date = self._form_label("일 자")
        lbl_date.setFixedWidth(64)
        row0.addWidget(lbl_date)
        self.date_edit = QDateEdit(QDate.currentDate())
        self.date_edit.setObjectName("whiteEdit")
        self.date_edit.setCalendarPopup(True)
        self.date_edit.setDisplayFormat("yyyy-MM-dd")
        self.date_edit.setFixedWidth(98)
        row0.addWidget(self.date_edit)
        row0.addSpacing(1)
        lbl_t1 = self._form_label("1차 시간", small=True)
        lbl_t1.setFixedWidth(56)
        row0.addWidget(lbl_t1)
        self.first_time_edit = QLineEdit("00:00")
        self.first_time_edit.setObjectName("whiteEdit")
        self.first_time_edit.setReadOnly(True)
        self.first_time_edit.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.first_time_edit.setFixedWidth(46)
        row0.addWidget(self.first_time_edit)
        lbl_t2 = self._form_label("2차 시간", small=True)
        lbl_t2.setFixedWidth(56)
        row0.addWidget(lbl_t2)
        self.second_time_edit = QLineEdit("00:00")
        self.second_time_edit.setObjectName("whiteEdit")
        self.second_time_edit.setReadOnly(True)
        self.second_time_edit.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.second_time_edit.setFixedWidth(46)
        row0.addWidget(self.second_time_edit)
        row0.addStretch(1)
        outer.addLayout(row0)

        # ---- 2열 폼 그리드 --------------------------------------------------
        g = QGridLayout()
        g.setContentsMargins(0, 0, 0, 0)
        g.setHorizontalSpacing(4)
        g.setVerticalSpacing(4)

        self.vehicle_edit = QLineEdit()
        self.vehicle_edit.setObjectName("pinkEdit")
        self.vehicle_edit.setPlaceholderText("차량 번호")
        self.company_edit = QLineEdit()
        self.company_edit.setObjectName("pinkEdit")
        self.item_edit = QLineEdit()
        self.item_edit.setObjectName("pinkEdit")
        self.customer_edit = QLineEdit()
        self.customer_edit.setObjectName("pinkEdit")

        self.driver_edit = QLineEdit()
        self.driver_edit.setObjectName("whiteEdit")
        self.seq_edit = QLineEdit("")
        self.seq_edit.setObjectName("whiteEdit")
        self.seq_edit.setAlignment(Qt.AlignmentFlag.AlignCenter)

        # 단가·금액 칸 (show_price=ON 일 때만 보인다)
        self.unit_price_label = self._form_label("단 가")
        self.unit_price_edit = QLineEdit("")
        self.unit_price_edit.setObjectName("whiteEdit")
        self.unit_price_edit.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.amount_title_label = self._form_label("금 액")
        self.amount_label = QLabel("0")
        self.amount_label.setObjectName("amountBox")
        self.amount_label.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.amount_label.setMinimumHeight(20)
        self.price_widgets = [
            self.unit_price_label, self.unit_price_edit,
            self.amount_title_label, self.amount_label,
        ]

        # 감량(kg) + 담당자 / 탑승 인원
        loss_cell = QWidget()
        lh = QHBoxLayout(loss_cell)
        lh.setContentsMargins(0, 0, 0, 0)
        lh.setSpacing(3)
        self.loss_kg_edit = QLineEdit("0")
        self.loss_kg_edit.setObjectName("whiteEdit")
        self.loss_kg_edit.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.loss_kg_edit.setFixedWidth(48)
        self.loss_kg_edit.setToolTip("감량(kg) — |1차-2차| 에서 뺄 무게")
        lh.addWidget(self.loss_kg_edit, 0)
        mgr_lbl = self._form_label("담당자", small=True)
        mgr_lbl.setFixedWidth(46)
        lh.addWidget(mgr_lbl, 0)
        self.manager_combo = QComboBox()
        self.manager_combo.setObjectName("whiteEdit")
        self.manager_combo.setEditable(True)
        lh.addWidget(self.manager_combo, 1)

        self.passengers_edit = QLineEdit("0")
        self.passengers_edit.setObjectName("whiteEdit")
        self.passengers_edit.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)

        self.note_edit = QPlainTextEdit()
        self.note_edit.setObjectName("plainEdit")
        self.note_edit.setFixedHeight(58)
        self.note_edit.setTabChangesFocus(True)

        self.direction_combo = QComboBox()
        self.direction_combo.setObjectName("whiteEdit")
        self.direction_combo.addItems(DIRECTIONS)

        self.measure_btn = QPushButton("계량(F8)")
        self.measure_btn.setObjectName("measureBtn")
        self.measure_btn.setToolTip("현재 모드(1차/2차/1회)로 계량을 저장·완료합니다 (F8)")

        rows = [
            ("차량 번호", self.vehicle_edit, "운전자", self.driver_edit),
            ("소속 회사", self.company_edit, "순 번", self.seq_edit),
            ("품 명", self.item_edit, "단 가", self.unit_price_edit),
            ("거 래 처", self.customer_edit, "금 액", self.amount_label),
        ]
        for r, (l1, w1, l2, w2) in enumerate(rows):
            lab1 = self._form_label(l1)
            lab1.setFixedWidth(64)
            # 단가·금액 파란 라벨은 price_widgets 와 같은 위젯을 써서 show_price OFF 때 함께 숨긴다
            if l2 == "단 가":
                lab2 = self.unit_price_label
            elif l2 == "금 액":
                lab2 = self.amount_title_label
            else:
                lab2 = self._form_label(l2)
            lab2.setFixedWidth(56)
            g.addWidget(lab1, r, 0)
            g.addWidget(w1, r, 1)
            g.addWidget(lab2, r, 2)
            g.addWidget(w2, r, 3)

        lab_loss = self._form_label("감량(kg)", small=True)
        lab_loss.setFixedWidth(64)
        lab_pass = self._form_label("탑승 인원", small=True)
        lab_pass.setFixedWidth(56)
        g.addWidget(lab_loss, 4, 0)
        g.addWidget(loss_cell, 4, 1)
        g.addWidget(lab_pass, 4, 2)
        g.addWidget(self.passengers_edit, 4, 3)

        lab_note = self._form_label("비 고")
        lab_note.setFixedWidth(64)
        lab_dir = self._form_label("입/출구분", small=True)
        lab_dir.setFixedWidth(56)
        g.addWidget(lab_note, 5, 0, 2, 1)
        g.addWidget(self.note_edit, 5, 1, 2, 1)
        g.addWidget(lab_dir, 5, 2)
        g.addWidget(self.direction_combo, 5, 3)
        btn_wrap = QHBoxLayout()
        btn_wrap.setContentsMargins(0, 0, 0, 0)
        btn_wrap.addWidget(self.measure_btn)
        btn_wrap.addStretch(1)
        g.addLayout(btn_wrap, 6, 2, 1, 2)

        g.setColumnMinimumWidth(0, 64)
        g.setColumnStretch(1, 1)
        g.setColumnMinimumWidth(2, 56)
        g.setColumnStretch(3, 0)
        g.setColumnMinimumWidth(3, 92)
        outer.addLayout(g)
        return panel

    # ------------------------------------------------------------------ #
    def _build_button_panel(self) -> QFrame:
        panel = QFrame()
        panel.setObjectName("buttonPanel")
        v = QVBoxLayout(panel)
        v.setContentsMargins(4, 4, 4, 4)
        v.setSpacing(4)

        self.first_btn = self._mk_button("1차(F5)", "1차 계량 모드 — 차량 정보를 입력하고 [계량(F8)] (F5)")
        self.second_btn = self._mk_button("2차(F6)", "2차 계량 모드 — 「1차 계량」 표에서 차량을 클릭한 뒤 [계량(F8)] (F6)")
        self.single_btn = self._mk_button("1회(F7)", "1회 계량 — 한 번 잰 중량을 그대로 실중량으로 완료 (F7)")
        self.cancel_btn = self._mk_button("취소(F4)", "입력 칸과 선택을 지우고 1차 대기로 돌아갑니다 (F4)")
        self.manual_btn = self._mk_button(
            "수동", "수동 입력 — 켜면 1차 중량·2차 중량 칸을 키보드로 직접 고칠 수 있습니다",
            checkable=True,
        )
        row1 = [self.first_btn, self.second_btn, self.single_btn, self.cancel_btn, self.manual_btn]
        h1 = QHBoxLayout()
        h1.setContentsMargins(0, 0, 0, 0)
        h1.setSpacing(4)
        for b in row1:
            h1.addWidget(b)
        h1.addStretch(1)
        v.addLayout(h1)

        self.dispatch_btn = self._mk_button("배차선택", "등록 차량 또는 1차 대기 차량을 골라 폼에 채웁니다")
        self.revert_btn = self._mk_button("2차->1차", "선택한 완료 기록을 1차 계량 대기 상태로 되돌립니다")
        self.delete_first_btn = self._mk_button("1차삭제", "선택한 1차 계량 대기 기록을 삭제합니다")
        self.vehicle_btn = self._mk_button("차량등록", "차량 기본정보(차량번호·회사·거래처·품명·운전자·공차중량) 등록")
        self.slip_btn = self._mk_button("전표(P)", "선택한 기록의 계량증명서(기본 A4 3연식 가로) 미리보기/인쇄 (P / Ctrl+P)")
        row2 = [self.dispatch_btn, self.revert_btn, self.delete_first_btn, self.vehicle_btn, self.slip_btn]
        h2 = QHBoxLayout()
        h2.setContentsMargins(0, 0, 0, 0)
        h2.setSpacing(4)
        for b in row2:
            h2.addWidget(b)
        h2.addStretch(1)
        v.addLayout(h2)
        return panel

    @staticmethod
    def _mk_button(text: str, tip: str = "", checkable: bool = False) -> QPushButton:
        b = QPushButton(text)
        b.setObjectName("classicBtn")
        b.setFixedSize(72, 26)
        b.setCheckable(checkable)
        if tip:
            b.setToolTip(tip)
        return b

    # ------------------------------------------------------------------ #
    @staticmethod
    def _setup_classic_table(table: QTableWidget) -> None:
        table.verticalHeader().setVisible(True)
        table.verticalHeader().setFixedWidth(18)
        table.verticalHeader().setDefaultSectionSize(22)
        table.verticalHeader().setMinimumSectionSize(18)
        table.horizontalHeader().setFixedHeight(24)
        table.setEditTriggers(QAbstractItemView.EditTrigger.NoEditTriggers)
        table.setSelectionBehavior(QAbstractItemView.SelectionBehavior.SelectRows)
        table.setSelectionMode(QAbstractItemView.SelectionMode.SingleSelection)
        table.setAlternatingRowColors(False)
        table.setSortingEnabled(False)
        table.setShowGrid(True)
        table.setWordWrap(False)
        table.setFocusPolicy(Qt.FocusPolicy.StrongFocus)

    def _configure_done_table(self, table: QTableWidget) -> None:
        headers = done_headers(self.show_price)
        table.setColumnCount(len(headers))
        table.setHorizontalHeaderLabels(headers)
        hh = table.horizontalHeader()
        for i in range(len(headers)):
            hh.setSectionResizeMode(i, QHeaderView.ResizeMode.Fixed)
        hh.setSectionResizeMode(2, QHeaderView.ResizeMode.Stretch)   # 차량번호
        table.setColumnWidth(0, 76)   # 시간2
        table.setColumnWidth(1, 44)   # 순번
        table.setColumnWidth(3, 72)   # 1차중량
        table.setColumnWidth(4, 72)   # 2차중량
        table.setColumnWidth(5, 72)   # 실중량
        if self.show_price and len(headers) >= 8:
            table.setColumnWidth(6, 60)   # 단가
            table.setColumnWidth(7, 84)   # 금액

    # ------------------------------------------------------------------ #
    # 대화상자 (통신 설정 · 환경설정 · 보고서)
    # ------------------------------------------------------------------ #
    def _build_dialogs(self) -> None:
        # ---- 통신 설정 / 연결 ---------------------------------------------
        self.comm_dialog = QDialog(self)
        self.comm_dialog.setWindowTitle("통신 설정 / 연결")
        self.comm_dialog.resize(640, 190)
        cv = QVBoxLayout(self.comm_dialog)
        cv.setContentsMargins(8, 8, 8, 8)
        cv.setSpacing(6)
        self.comm = CommBar()
        cv.addWidget(self.comm)
        hint = QLabel(
            "CI-200 RS-232C 설정: F26=00(Device ID), F27=0(8N1), F28=4(9600bps), "
            "F29=1(PC), F30=0(22바이트 CAS), F31=1(연속전송)"
        )
        hint.setWordWrap(True)
        cv.addWidget(hint)
        crow = QHBoxLayout()
        self.comm_state_label = QLabel("연결 안 됨")
        self.comm_close_btn = QPushButton("닫기")
        self.comm_close_btn.clicked.connect(self.comm_dialog.close)
        crow.addWidget(self.comm_state_label, 1)
        crow.addWidget(self.comm_close_btn)
        cv.addLayout(crow)

        # ---- 환경설정 -----------------------------------------------------
        self.settings_dialog = QDialog(self)
        self.settings_dialog.setWindowTitle("환경설정")
        self.settings_dialog.resize(860, 520)
        sv = QVBoxLayout(self.settings_dialog)
        sv.setContentsMargins(8, 8, 8, 8)
        sv.addWidget(self._build_settings_widget(), 1)

        # ---- 보고서 / 기간조회 / 엑셀 --------------------------------------
        self.report_dialog = QDialog(self)
        self.report_dialog.setWindowTitle("보고서 / 기간조회 / 엑셀")
        self.report_dialog.resize(1040, 640)
        rv = QVBoxLayout(self.report_dialog)
        rv.setContentsMargins(8, 8, 8, 8)
        rv.setSpacing(5)
        fmt_row = QHBoxLayout()
        fmt_row.addWidget(QLabel("계량증명서 양식"))
        self.print_format_combo = QComboBox()
        self.print_format_combo.addItem("A4 3연식(가로)", "A4_3")
        self.print_format_combo.addItem("80mm", "80mm")
        self.print_format_combo.addItem("A4 1매", "A4")
        self.print_format_combo.setMaximumWidth(170)
        self.print_format_combo.setToolTip("계량증명서 인쇄 양식 (기본 A4 가로 3연식)")
        fmt_row.addWidget(self.print_format_combo)
        fmt_row.addStretch(1)
        self.report_close_btn = QPushButton("닫기")
        self.report_close_btn.clicked.connect(self.report_dialog.close)
        fmt_row.addWidget(self.report_close_btn)
        rv.addLayout(fmt_row)
        rv.addWidget(self._build_report_widget(), 1)

    def _build_settings_widget(self) -> QWidget:
        w = QWidget()
        lay = QVBoxLayout(w)
        lay.setContentsMargins(4, 4, 4, 4)
        lay.setSpacing(8)

        cols = QHBoxLayout()
        cols.setSpacing(10)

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
            "켜면 메인 화면 입력 폼·완료 표·보고서 표·계량증명서·엑셀에 단가와 금액이 표시됩니다.\n"
            "기본은 꺼짐(숨김)입니다."
        )
        self.set_auto_print = QCheckBox("계량 완료 시 계량증명서 자동 출력")
        self.set_auto_print.setToolTip(
            "켜면 2차 계량/1회 계량 완료 직후 기본 프린터로 계량증명서를 바로 인쇄합니다."
        )
        self.set_allow_unstable = QCheckBox("불안정(US) 상태에서도 계량 허용")
        self.set_allow_unstable.setToolTip(
            "켜면 중량이 아직 안정(ST)되지 않고 불안정(US) 표시일 때도 [계량(F8)]으로 저장합니다.\n"
            "과부하(OL) 또는 저울 연결이 끊긴 상태는 여전히 막힙니다 (수동 입력은 설정과 관계없이 항상 가능).\n"
            "기본은 켜짐입니다."
        )
        self.set_vehicle_popup = QCheckBox("차량번호 클릭 시 저장 목록 자동 표시")
        self.set_vehicle_popup.setToolTip(
            "켜면 차량 번호 칸을 누르거나 커서를 두면 차량등록·과거 계량의 저장 차량번호 목록이 바로 펼쳐집니다.\n"
            "글자를 치면 목록이 바로 걸러지고, 고르면 소속회사·품명·거래처·운전자·탑승인원 등이 자동으로 채워집니다.\n"
            "기본은 켜짐입니다."
        )

        form_right.addRow("기본 계량 단위", self.set_unit)
        form_right.addRow("단가 단위", self.set_price_unit)
        form_right.addRow("COM 포트", self.set_port)
        form_right.addRow("보드레이트", self.set_baud)
        form_right.addRow("인쇄 양식", self.set_print_format)
        form_right.addRow("계량번호 접두어", self.set_prefix)
        form_right.addRow("", self.set_show_price)
        form_right.addRow("", self.set_auto_print)
        form_right.addRow("", self.set_allow_unstable)
        form_right.addRow("", self.set_vehicle_popup)
        cols.addWidget(box_right, 1)
        lay.addLayout(cols)

        row = QHBoxLayout()
        self.settings_save_btn = QPushButton("설정 저장")
        self.settings_reload_btn = QPushButton("되돌리기")
        self.settings_close_btn = QPushButton("닫기")
        self.settings_close_btn.clicked.connect(self.settings_dialog.close)
        row.addWidget(self.settings_save_btn)
        row.addWidget(self.settings_reload_btn)
        row.addStretch(1)
        row.addWidget(self.settings_close_btn)
        lay.addLayout(row)

        self.db_path_label = QLabel(
            f"데이터베이스 파일: {os.path.abspath(self.db.path)}\n"
            "이 파일 하나에 모든 계량 기록과 설정이 저장됩니다. 백업은 이 파일을 복사하면 됩니다."
        )
        self.db_path_label.setStyleSheet("color:#404040; font-size:9pt;")
        lay.addWidget(self.db_path_label)
        lay.addStretch(1)

        self.set_port.setMinimumWidth(140)
        return w

    def _build_report_widget(self) -> QWidget:
        w = QWidget()
        lay = QVBoxLayout(w)
        lay.setContentsMargins(4, 4, 4, 4)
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
            "background:#e8ecf4; border:2px groove #bcb8b0; padding:5px 8px; font-weight:800;"
        )
        lay.addWidget(self.summary_label)

        self.report_table = QTableWidget(0, len(DONE_HEADERS))
        self.report_table.setObjectName("classicTable")
        self.report_table.setHorizontalHeaderLabels(DONE_HEADERS)
        self._setup_classic_table(self.report_table)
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

    # ================================================================== #
    # 단축키 — F5(1차) · F6(2차) · F7(1회) · F4(취소) · F8(계량) · Ctrl+P(전표)
    # ================================================================== #
    def _install_shortcuts(self) -> None:
        self._shortcuts = []
        mapping = (
            ("shortcut_first", Qt.Key.Key_F5, self._on_first_mode),
            ("shortcut_second", Qt.Key.Key_F6, self._on_second_mode),
            ("shortcut_single", Qt.Key.Key_F7, self._on_single_mode),
            ("shortcut_cancel", Qt.Key.Key_F4, self._on_cancel),
            ("shortcut_measure", Qt.Key.Key_F8, self._on_measure),
            ("shortcut_print", QKeySequence("Ctrl+P"), self._on_print_ticket),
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
        # 메뉴
        self.act_comm.triggered.connect(self.open_comm_dialog)
        self.act_settings.triggered.connect(self.open_settings_dialog)
        self.act_sim.toggled.connect(self._on_sim_action_toggled)
        self.act_exit.triggered.connect(self.close)
        self.act_vehicle.triggered.connect(self.open_vehicle_dialog)
        self.act_report.triggered.connect(self.open_report_dialog)
        self.act_slip_preview.triggered.connect(self._on_print_ticket)
        self.act_slip_pdf.triggered.connect(self._on_save_pdf)

        # 통신/시뮬레이터 (통신 설정 대화상자 안)
        self.comm.refresh_ports_btn.clicked.connect(self._on_refresh_ports_clicked)
        self.comm.connect_btn.toggled.connect(self._on_connect_toggled)
        self.comm.sim_btn.toggled.connect(self._on_sim_toggled)
        self.comm.sim_enter_btn.clicked.connect(self._on_sim_enter)
        self.comm.sim_zero_btn.clicked.connect(self._on_sim_zero)
        self.comm.sim_overload_btn.toggled.connect(self._on_sim_overload)
        self.comm.sim_unstable_btn.toggled.connect(self._on_sim_unstable)

        # 버튼 2줄
        self.first_btn.clicked.connect(self._on_first_mode)
        self.second_btn.clicked.connect(self._on_second_mode)
        self.single_btn.clicked.connect(self._on_single_mode)
        self.cancel_btn.clicked.connect(self._on_cancel)
        self.manual_btn.toggled.connect(self._on_manual_toggled)
        self.dispatch_btn.clicked.connect(self._on_dispatch)
        self.revert_btn.clicked.connect(self._on_revert_to_first)
        self.delete_first_btn.clicked.connect(self._on_delete_first)
        self.vehicle_btn.clicked.connect(self.open_vehicle_dialog)
        self.slip_btn.clicked.connect(self._on_print_ticket)
        self.measure_btn.clicked.connect(self._on_measure)

        # 입력 칸 즉시 미리 계산
        self.loss_kg_edit.textChanged.connect(lambda _t: self._recalc_preview())
        self.first_weight_edit.textChanged.connect(lambda _t: self._recalc_preview())
        self.second_weight_edit.textChanged.connect(lambda _t: self._recalc_preview())
        self.unit_price_edit.textChanged.connect(lambda _t: self._recalc_preview())

        # 표 클릭/선택
        self.waiting_table.cellClicked.connect(self._on_waiting_clicked)
        self.waiting_table.cellDoubleClicked.connect(self._on_waiting_clicked)
        self.waiting_table.itemSelectionChanged.connect(
            lambda: self._update_markers(self.waiting_table))
        self.done_table.cellClicked.connect(self._on_done_clicked)
        self.done_table.cellDoubleClicked.connect(self._on_done_double_clicked)
        self.done_table.itemSelectionChanged.connect(
            lambda: self._update_markers(self.done_table))
        self.report_table.cellClicked.connect(self._on_report_clicked)

        # 보고서 대화상자
        self.search_btn.clicked.connect(lambda: self._on_report_search())
        self.today_btn.clicked.connect(self._on_today_clicked)
        self.month_btn.clicked.connect(self._on_month_clicked)
        self.export_btn.clicked.connect(self._on_export_excel)
        self.done_print_btn.clicked.connect(self._on_print_selected_done)
        self.list_print_btn.clicked.connect(self._on_print_list)
        for e in (self.flt_vehicle, self.flt_customer, self.flt_item):
            e.returnPressed.connect(lambda: self._on_report_search())
        self.print_format_combo.currentIndexChanged.connect(self._on_print_format_changed)

        # 환경설정
        self.settings_save_btn.clicked.connect(self._on_save_settings)
        self.settings_reload_btn.clicked.connect(self._load_settings_into_form)

    # ================================================================== #
    # keyPressEvent — QShortcut 이 못 받은 키 보완 (P = 전표)
    # ================================================================== #
    def keyPressEvent(self, event):  # noqa: N802 (Qt 이름)
        key = event.key()
        if key == Qt.Key.Key_F5:
            self._on_first_mode()
            return
        if key == Qt.Key.Key_F6:
            self._on_second_mode()
            return
        if key == Qt.Key.Key_F7:
            self._on_single_mode()
            return
        if key == Qt.Key.Key_F4:
            self._on_cancel()
            return
        if key == Qt.Key.Key_F8:
            self._on_measure()
            return
        if key == Qt.Key.Key_P and not (event.modifiers() & (
                Qt.KeyboardModifier.ControlModifier | Qt.KeyboardModifier.AltModifier)):
            fw = self.focusWidget()
            if not isinstance(fw, (QLineEdit, QPlainTextEdit)):
                if not (isinstance(fw, QComboBox) and fw.isEditable()):
                    self._on_print_ticket()
                    return
        super().keyPressEvent(event)

    # ================================================================== #
    # 대화상자 열기
    # ================================================================== #
    def open_comm_dialog(self) -> None:
        self.comm_dialog.show()
        self.comm_dialog.raise_()
        self.comm_dialog.activateWindow()

    def open_settings_dialog(self) -> None:
        self._load_settings_into_form()
        self.settings_dialog.show()
        self.settings_dialog.raise_()
        self.settings_dialog.activateWindow()

    def open_report_dialog(self) -> None:
        self._on_report_search(silent=True)
        self.report_dialog.show()
        self.report_dialog.raise_()
        self.report_dialog.activateWindow()

    def open_vehicle_dialog(self) -> None:
        dlg = _VehicleDialog(self.db, self)
        dlg.exec()
        self._refresh_completers()

    # ================================================================== #
    # 모드 (1차 / 2차 / 1회)
    # ================================================================== #
    def _set_mode(self, mode: str) -> None:
        if mode not in (MODE_FIRST, MODE_SECOND, MODE_SINGLE):
            mode = MODE_FIRST
        self.mode = mode
        for btn, key in (
            (getattr(self, "first_btn", None), MODE_FIRST),
            (getattr(self, "second_btn", None), MODE_SECOND),
            (getattr(self, "single_btn", None), MODE_SINGLE),
        ):
            if btn is None:
                continue
            btn.setProperty("active", "true" if key == mode else "false")

    def _mode_after_complete(self) -> str:
        return MODE_FIRST

    def _on_first_mode(self) -> None:
        """[1차(F5)] — 1차 계량 모드. 폼을 비우고 차량 번호부터 채우게 한다."""
        self._clear_form(silent=True)
        self._set_mode(MODE_FIRST)
        self._focus_vehicle_field()
        self._notify("1차 대기 — 차량 번호·품명·거래처를 입력하고 [계량(F8)]을 누르세요.", 6000)

    def _on_second_mode(self) -> None:
        """[2차(F6)] — 1차 계량 표에서 고른 차량을 2차 계량 대상으로 잡는다."""
        rec = self._find_target_waiting()
        if rec is None:
            self._set_mode(MODE_SECOND)
            if not self.db.get_waiting():
                QMessageBox.information(
                    self, "2차 계량",
                    "1차 계량을 마친 대기 차량이 없습니다.\n"
                    "먼저 [1차(F5)] → [계량(F8)]로 1차 계량을 저장하세요.",
                )
            else:
                QMessageBox.information(
                    self, "2차 계량",
                    "「1차 계량」 표에서 2차 계량할 차량을 먼저 클릭하세요.",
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
            self._fill_form_from_record(rec)
        self._set_mode(MODE_SECOND)
        self._sync_form()
        self._notify(
            f"2차 대기 — {rec['weigh_no']} · {rec['vehicle_no']} · "
            f"1차 {_fmt_weight_trim(rec['first_weight'])} {rec.get('unit', 'kg')} — "
            "중량이 안정되면 [계량(F8)]", 6000,
        )

    def _on_single_mode(self) -> None:
        """[1회(F7)] — 한 번 잰 중량을 그대로 실중량으로 완료하는 1회 계량."""
        self._clear_form(silent=True)
        self._set_mode(MODE_SINGLE)
        self._focus_vehicle_field()
        self._notify(
            "1회 계량 — 차량 정보를 입력하고 한 번 잰 중량으로 [계량(F8)]을 누르세요.", 6000,
        )

    def _on_cancel(self) -> None:
        """[취소(F4)] — 입력 칸과 선택을 지우고 1차 대기로 돌아간다."""
        self._clear_form(silent=False)
        self._set_mode(MODE_FIRST)
        self._notify("취소 — 입력과 선택을 지웠습니다. (1차 대기)", 4000)

    def _on_measure(self) -> None:
        """[계량(F8)] — 현재 모드에 맞게 1차 저장 / 2차 완료 / 1회 완료."""
        if self.mode == MODE_SECOND:
            self._do_complete_second()
        elif self.mode == MODE_SINGLE:
            self._do_single_complete()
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
        self._notify("시리얼 포트 목록을 다시 읽었습니다.", 3000)

    # ---- 시리얼 ----------------------------------------------------------
    def _start_serial(self, port: str, baud: int) -> None:
        self._stop_serial(keep_button_state=True)
        self.db.set_setting("com_port", port)
        self.db.set_setting("baudrate", str(baud))
        self._reader = SerialReader(
            port=port, baudrate=baud,
            on_frame=self._push_frame, on_status=self._push_status,
        )
        self._reader.start()
        self._set_comm_status(f"{port} 연결 중...", "#a05a00")
        self._notify(f"{port} ({baud}bps) 연결 시도 중...", 4000)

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
        self.led_bar.show_no_frame()
        self.led_bar.set_connected(False)
        self.led_bar.set_mode("SIM" if self._sim is not None else "CI-200")
        self._set_comm_status("연결 안 됨", "#404040")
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
            self._notify("시리얼 연결을 해제했습니다.", 3000)

    # ---- 시뮬레이터 ------------------------------------------------------
    def _start_simulator(self) -> None:
        self._stop_simulator(update_button=False)
        self._sim = Simulator(
            on_frame=self._push_frame, on_status=self._push_status,
            device_id=0, unit="kg",
        )
        self._sim.start()
        self.comm.sim_bar.setEnabled(True)
        self.comm.sim_bar.setVisible(True)
        self._reset_sim_buttons()
        self.led_bar.set_mode("SIM")
        self.led_bar.set_connected(True)
        self._notify("시뮬레이터 시작 — 목표 중량을 정하고 [차량 진입]을 누르세요.", 5000)
        self._sync_form()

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
        self.led_bar.show_no_frame()
        self.led_bar.set_connected(False)
        self.led_bar.set_mode("CI-200")
        self._set_comm_status("연결 안 됨", "#404040")
        self._sync_form()

    def _on_sim_toggled(self, checked: bool) -> None:
        # 메뉴 체크 상태 동기화
        self.act_sim.blockSignals(True)
        self.act_sim.setChecked(checked)
        self.act_sim.blockSignals(False)
        if checked:
            if self.comm.connect_btn.isChecked():
                self._stop_serial()
            self._start_simulator()
        else:
            self._stop_simulator()
            self._notify("시뮬레이터를 중지했습니다.", 3000)

    def _on_sim_action_toggled(self, checked: bool) -> None:
        if self.comm.sim_btn.isChecked() != checked:
            self.comm.sim_btn.setChecked(checked)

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
        self._notify(f"시뮬레이터: 차량 진입 — 목표 {target:,.0f} kg 로 상승 중...", 4000)

    def _on_sim_zero(self) -> None:
        if self._sim is None:
            return
        self._reset_sim_buttons()
        self._sim.set_status(None)
        self._sim.zero()
        self._notify("시뮬레이터: 영점으로 복귀", 3000)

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
    def _set_comm_status(self, text: str, color: str = "#404040") -> None:
        self.comm.set_connection_status(text, color)
        if hasattr(self, "comm_state_label"):
            self.comm_state_label.setText(text)

    # ================================================================== #
    # 수신 이벤트 처리 (GUI 스레드)
    # ================================================================== #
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
        self.led_bar.set_connected(True)
        self.led_bar.set_mode("SIM" if self._sim is not None else "CI-200")
        if frame.status == "OL" or frame.weight is None:
            self.led_bar.set_weight("----")
        else:
            self.led_bar.set_weight(format_led_weight(frame.weight))
        self.led_bar.set_state(frame.status)
        self._sync_form()

    def _handle_status_event(self, state: str, message: str) -> None:
        colors = {
            "connected": "#1e6b2e",
            "connecting": "#a05a00",
            "reconnecting": "#a05a00",
            "error": "#a02020",
            "disconnected": "#404040",
        }
        self._set_comm_status(message or state, colors.get(state, "#404040"))
        connected = state == "connected"
        self.led_bar.set_connected(connected)
        if state in ("error", "disconnected", "reconnecting"):
            self._last_frame = None
            self.led_bar.show_no_frame()
            self._sync_form()
        if message:
            self._notify(message, 6000)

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

    def _loss_kg_value(self) -> Optional[float]:
        raw = (self.loss_kg_edit.text() or "").strip().replace(",", "").replace(" ", "")
        if raw in ("", "-", "--"):
            return 0.0
        try:
            v = float(raw)
        except ValueError:
            return None
        if v < 0:
            v = 0.0
        return v

    def _current_unit_price(self) -> float:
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
        """입력 칸의 1차/2차 중량과 감량(kg)으로 실중량(·금액)을 미리 계산한다."""
        if getattr(self, "_syncing", False):
            return
        w1 = _parse_number(self.first_weight_edit.text())
        raw2 = (self.second_weight_edit.text() or "").strip()
        if raw2 == "1회":
            w2 = 0.0
        elif raw2 == "":
            # 1회 계량에서 2차 칸을 비우면 0(단발), 2차 대기에서 비어 있으면 중량 미수신
            w2 = 0.0 if self.mode == MODE_SINGLE else None
        else:
            w2 = _parse_number(raw2)
        loss = self._loss_kg_value()
        if loss is None:
            loss = 0.0
        self._syncing = True
        try:
            if w1 is None or w2 is None:
                self.net_value_edit.setText("0")
                if self.show_price:
                    self.amount_label.setText("0")
                else:
                    self.amount_label.setText("0")
                return
            base = calc_net_weight(w1, w2)
            loss_w = min(base, float(loss))
            net = max(0.0, round(base - loss_w, 3))
            self.net_value_edit.setText(_fmt_weight_trim(net))
            if self.show_price:
                amount = self._calc_amount_preview(net)
                self.amount_label.setText(f"{amount:,}")
            else:
                self.amount_label.setText("0")
        finally:
            self._syncing = False

    def _sync_form(self) -> None:
        """수신 프레임·선택 기록 변화에 맞춰 중량판·시각 표시를 갱신한다.

        사용자가 직접 입력하는 글자(차량·품목·거래처·기사·비고·감량)는 건드리지 않는다.
        """
        if getattr(self, "_syncing", False):
            return
        rec = self._refresh_current_record()
        manual = self.manual_btn.isChecked()
        live = self._live_weight()
        default_unit = self.db.get_setting("unit") or "kg"
        unit = (rec.get("unit") if rec else None) or \
            (self._live_unit() if live is not None else default_unit)

        now_hm = datetime.now().strftime("%H:%M")
        self._syncing = True
        try:
            if rec is not None:
                self.first_time_edit.setText(_hm(rec.get("first_time")))
                if rec.get("second_time"):
                    self.second_time_edit.setText(_hm(rec.get("second_time")))
                elif rec.get("status") == STATUS_WAITING:
                    self.second_time_edit.setText(now_hm)
                else:
                    self.second_time_edit.setText("--:--")
            else:
                self.first_time_edit.setText(now_hm)
                self.second_time_edit.setText(now_hm)

            if not manual:
                if rec is not None and rec.get("status") == STATUS_DONE:
                    fw = rec.get("first_weight")
                    self.first_weight_edit.setText(
                        _fmt_weight_trim(fw) if fw is not None else "0")
                    if rec.get("single_shot"):
                        self.second_weight_edit.setText("1회")
                    else:
                        sw = rec.get("second_weight")
                        self.second_weight_edit.setText(
                            _fmt_weight_trim(sw) if sw is not None else "0")
                elif rec is not None and rec.get("status") == STATUS_WAITING:
                    fw = rec.get("first_weight")
                    self.first_weight_edit.setText(
                        _fmt_weight_trim(fw) if fw is not None else "0")
                    self.second_weight_edit.setText(
                        format_led_weight(live) if live is not None else "")
                elif self.mode == MODE_SINGLE:
                    self.first_weight_edit.setText(
                        format_led_weight(live) if live is not None else "0")
                    self.second_weight_edit.setText("0")
                else:
                    self.first_weight_edit.setText(
                        format_led_weight(live) if live is not None else "0")
                    self.second_weight_edit.setText("0")

            for bar in (self.weight_first_bar, self.weight_second_bar, self.weight_net_bar):
                bar.unit_label.setText(str(unit).upper())
        finally:
            self._syncing = False
        self._recalc_preview()

    def _fill_form_from_record(self, rec: Dict[str, Any]) -> None:
        """선택한 기록의 모든 값을 입력 폼에 채운다."""
        src_time = rec.get("first_time") or rec.get("created_at") or ""
        try:
            dt = datetime.strptime(str(src_time)[:19], "%Y-%m-%d %H:%M:%S")
            self.date_edit.setDate(QDate(dt.year, dt.month, dt.day))
        except ValueError:
            pass
        self._syncing = True
        try:
            self.vehicle_edit.setText(rec.get("vehicle_no") or "")
            self.company_edit.setText(rec.get("company_affil") or "")
            self.customer_edit.setText(rec.get("customer") or "")
            self.item_edit.setText(rec.get("item") or "")
            self.driver_edit.setText(rec.get("driver") or "")
            self.note_edit.setPlainText(rec.get("note") or "")
            self.manager_combo.setCurrentText(rec.get("manager") or "")
            self.passengers_edit.setText(str(int(rec.get("passengers") or 0)))
            d = rec.get("direction") or "입고"
            self.direction_combo.setCurrentText(d if d in DIRECTIONS else "입고")
            self.seq_edit.setText(str(_seq_of(rec)) if _seq_of(rec) else "")

            # 감량(kg) — 새 컬럼 loss_kg 우선, 없으면 계산된 loss_weight / loss_pct 로 환산
            loss_val = float(rec.get("loss_kg") or 0)
            if loss_val <= 0:
                loss_val = float(rec.get("loss_weight") or 0)
            if loss_val <= 0 and float(rec.get("loss_pct") or 0) > 0:
                w1 = float(rec.get("first_weight") or 0)
                w2 = float(rec.get("second_weight") or 0)
                loss_val = round(calc_net_weight(w1, w2) * float(rec.get("loss_pct")) / 100.0, 3)
            self.loss_kg_edit.setText(_fmt_weight_trim(loss_val) if loss_val else "0")
            if self.show_price:
                up = rec.get("unit_price") or 0
                self.unit_price_edit.setText(_fmt_weight_trim(up) if up else "")

            self.first_time_edit.setText(_hm(rec.get("first_time")))
            if rec.get("second_time"):
                self.second_time_edit.setText(_hm(rec.get("second_time")))
            elif rec.get("status") == STATUS_WAITING:
                self.second_time_edit.setText(datetime.now().strftime("%H:%M"))
            else:
                self.second_time_edit.setText("--:--")

            fw = rec.get("first_weight")
            self.first_weight_edit.setText(_fmt_weight_trim(fw) if fw is not None else "0")
            if rec.get("status") == STATUS_DONE:
                if rec.get("single_shot"):
                    self.second_weight_edit.setText("1회")
                elif rec.get("second_weight") is not None:
                    self.second_weight_edit.setText(_fmt_weight_trim(rec.get("second_weight")))
                else:
                    self.second_weight_edit.setText("0")
            else:
                self.second_weight_edit.setText("")
        finally:
            self._syncing = False
        self._recalc_preview()

    def _form_fields(self) -> Dict[str, Any]:
        return {
            "vehicle_no": self.vehicle_edit.text().strip(),
            "company_affil": self.company_edit.text().strip(),
            "customer": self.customer_edit.text().strip(),
            "item": self.item_edit.text().strip(),
            "driver": self.driver_edit.text().strip(),
            "site": "",
            "note": self.note_edit.toPlainText().strip(),
            "manager": self.manager_combo.currentText().strip(),
            "passengers": _parse_int(self.passengers_edit.text(), 0),
            "direction": self.direction_combo.currentText().strip() or "입고",
        }

    def _form_datetime(self) -> datetime:
        d = self.date_edit.date()
        now = datetime.now()
        return datetime(d.year(), d.month(), d.day(), now.hour, now.minute, now.second)

    # ------------------------------------------------------------------ #
    def _on_manual_toggled(self, checked: bool) -> None:
        for edit in (self.first_weight_edit, self.second_weight_edit):
            edit.setReadOnly(not checked)
            edit.setProperty("manual", "true" if checked else "false")
            edit.style().unpolish(edit)
            edit.style().polish(edit)
        self.weight_first_bar.set_editable(checked)
        self.weight_second_bar.set_editable(checked)
        if checked:
            self._notify(
                "수동 입력 — 1차 중량·2차 중량 칸을 직접 고치고 [계량(F8)]을 누르세요.", 5000,
            )
        else:
            self._notify("수동 입력 OFF — CI-200 실시간 중량을 사용합니다.", 4000)
        self._sync_form()

    def _clear_form(self, silent: bool = False) -> None:
        self._syncing = True
        try:
            for e in (self.vehicle_edit, self.company_edit, self.item_edit,
                      self.customer_edit, self.driver_edit, self.seq_edit,
                      self.unit_price_edit):
                e.clear()
            self.note_edit.setPlainText("")
            self.manager_combo.setCurrentText("")
            self.passengers_edit.setText("0")
            self.direction_combo.setCurrentText("입고")
            self.date_edit.setDate(QDate.currentDate())
            self.loss_kg_edit.setText("0")
            now_hm = datetime.now().strftime("%H:%M")
            self.first_time_edit.setText(now_hm)
            self.second_time_edit.setText(now_hm)
            self.first_weight_edit.setText("")
            self.second_weight_edit.setText("0")
            self.net_value_edit.setText("0")
            self.amount_label.setText("0")
        finally:
            self._syncing = False
        self._selected_waiting_id = None
        self._current_record = None
        self.waiting_table.clearSelection()
        self.done_table.clearSelection()
        if hasattr(self, "report_table"):
            self.report_table.clearSelection()
        self._update_markers(self.waiting_table)
        self._update_markers(self.done_table)
        self._sync_form()
        if not silent:
            self._focus_vehicle_field()
            self._notify("화면을 청소했습니다. (입력 초기화)", 3000)

    # ------------------------------------------------------------------ #
    # 차량 번호 클릭 드롭다운 — 저장 차량번호(등록 차량 + 과거 계량) 목록
    # ------------------------------------------------------------------ #
    def _setup_vehicle_popup(self) -> None:
        """차량 번호 칸에 클릭·포커스 드롭다운을 붙인다 (분홍색 #f6dde2 스타일)."""
        self._vehicle_model = QStringListModel(self)
        comp = QCompleter(self._vehicle_model, self.vehicle_edit)
        comp.setCaseSensitivity(Qt.CaseSensitivity.CaseInsensitive)
        comp.setFilterMode(Qt.MatchFlag.MatchContains)
        comp.setCompletionMode(QCompleter.CompletionMode.PopupCompletion)
        comp.setMaxVisibleItems(14)
        popup = comp.popup()
        popup.setObjectName("vehiclePopup")
        # 팝업은 최상위 창이라 메인 창 스타일시트가 닿지 않을 수 있어 직접 지정한다
        popup.setStyleSheet(
            "QListView#vehiclePopup {"
            " background:#f6dde2; color:#000000;"
            " border:1px solid #808080;"
            " font-size:9.5pt; font-weight:700;"
            " selection-background-color:#0a55a8; selection-color:#ffffff; }"
        )
        self.vehicle_edit.setCompleter(comp)
        self.vehicle_completer = comp
        self._comp_vehicle_model = self._vehicle_model
        comp.activated.connect(self._on_vehicle_choice_activated)
        self._vehicle_popup_filter = _VehiclePopupFilter(self)
        self.vehicle_edit.installEventFilter(self._vehicle_popup_filter)
        self._refresh_vehicle_popup_list()

    def _refresh_vehicle_popup_list(self) -> None:
        """드롭다운 목록을 차량등록 + 과거 계량의 저장 차량번호로 다시 채운다."""
        model = getattr(self, "_vehicle_model", None)
        if model is None:
            return
        try:
            values = self.db.saved_vehicle_numbers()
        except Exception:
            values = []
        model.setStringList(values)

    def _show_vehicle_popup(self) -> None:
        """차량 번호 드롭다운을 바로 펼친다 (빈 칸이어도 전체 목록)."""
        if not getattr(self, "vehicle_popup_enabled", True):
            return
        comp = getattr(self, "vehicle_completer", None)
        if comp is None or not self.vehicle_edit.isEnabled():
            return
        self._refresh_vehicle_popup_list()
        prefix = self.vehicle_edit.text().strip()
        comp.setCompletionPrefix(prefix)
        popup = comp.popup()
        if comp.completionCount() <= 0:
            popup.hide()
            return
        popup.setMinimumWidth(max(self.vehicle_edit.width(), 120))
        comp.complete()

    def _hide_vehicle_popup(self) -> None:
        comp = getattr(self, "vehicle_completer", None)
        if comp is not None and comp.popup().isVisible():
            comp.popup().hide()

    def _focus_vehicle_field(self) -> None:
        """차량 번호 칸으로 커서를 옮기고 저장 목록 드롭다운을 연다."""
        self.vehicle_edit.setFocus()
        self.vehicle_edit.selectAll()
        if getattr(self, "vehicle_popup_enabled", True):
            QTimer.singleShot(0, self._show_vehicle_popup)

    def _on_vehicle_choice_activated(self, value) -> None:
        """드롭다운에서 차량번호를 고르면 저장 정보를 폼에 자동으로 채운다."""
        plate = value if isinstance(value, str) else ""
        if not plate:
            plate = self.vehicle_edit.text().strip()
        if plate:
            self._apply_saved_vehicle(plate)

    def _apply_saved_vehicle(self, plate: str) -> None:
        """차량번호의 저장 정보를 폼에 채운다.

        차량등록(vehicles) 우선, 없으면 같은 번호의 가장 최근 계량 기록을 쓴다.
        저장값이 비어 있는 칸은 지우지 않고 그대로 둔다.
        """
        plate = (plate or "").strip()
        if not plate:
            return
        src = self.db.get_vehicle(plate)
        if src is None:
            src = self.db.latest_weighing_by_vehicle(plate)
        if src is None:
            return
        self._syncing = True
        try:
            self.vehicle_edit.setText(plate)
            for attr, key in (
                ("company_edit", "company_affil"),
                ("item_edit", "item"),
                ("customer_edit", "customer"),
                ("driver_edit", "driver"),
            ):
                val = str(src.get(key) or "").strip()
                if val:
                    getattr(self, attr).setText(val)
            mgr = str(src.get("manager") or "").strip()
            if mgr:
                self.manager_combo.setCurrentText(mgr)
            try:
                pax = int(src.get("passengers") or 0)
            except (TypeError, ValueError):
                pax = 0
            if pax > 0:
                self.passengers_edit.setText(str(pax))
            d = str(src.get("direction") or "").strip()
            if d in DIRECTIONS:
                self.direction_combo.setCurrentText(d)
            if self.manual_btn.isChecked():
                tare = float(src.get("tare_weight") or 0)
                if tare > 0:
                    self.first_weight_edit.setText(_fmt_weight_trim(tare))
        finally:
            self._syncing = False
        self._sync_form()
        self._notify(f"차량 {plate} 정보를 채웠습니다 — [계량(F8)]", 4000)

    def _refresh_completers(self) -> None:
        # 차량 번호는 클릭 드롭다운 전용 completer(_setup_vehicle_popup)를 따로 쓴다
        self._refresh_vehicle_popup_list()
        for edit, model, values in (
            (self.customer_edit, getattr(self, "_comp_customer_model", None), self.db.autocomplete_customer()),
            (self.item_edit, getattr(self, "_comp_item_model", None), self.db.autocomplete_item()),
            (self.driver_edit, getattr(self, "_comp_driver_model", None), self.db.autocomplete_driver()),
        ):
            if model is None:
                model = QStringListModel(self)
                if edit is self.customer_edit:
                    self._comp_customer_model = model
                elif edit is self.item_edit:
                    self._comp_item_model = model
                else:
                    self._comp_driver_model = model
                comp = QCompleter(model, edit)
                comp.setCaseSensitivity(Qt.CaseSensitivity.CaseInsensitive)
                comp.setFilterMode(Qt.MatchFlag.MatchContains)
                comp.setCompletionMode(QCompleter.CompletionMode.PopupCompletion)
                edit.setCompleter(comp)
            model.setStringList(values)
        # 담당자 콤보
        cur = self.manager_combo.currentText()
        managers = self.db.autocomplete_manager()
        self.manager_combo.blockSignals(True)
        self.manager_combo.clear()
        self.manager_combo.addItems(managers)
        self.manager_combo.setCurrentText(cur)
        self.manager_combo.blockSignals(False)

    # ================================================================== #
    # 중량 소스 (CI-200 ST 프레임 또는 수동 입력)
    # ================================================================== #
    def _stable_frame_or_warn(self) -> Optional[CI200Frame]:
        f = self._last_frame
        if f is None:
            QMessageBox.warning(
                self, "중량 없음",
                "현재 저울 중량이 없습니다.\n\n"
                "· 실제 CI-200 이면 [파일(F) → 통신 설정 / 연결...]에서 COM 포트를 연결하세요.\n"
                "· 시험 중이면 [파일(F) → 시뮬레이터 켜기/끄기] 후 [차량 진입]을 누르세요.\n"
                "· 저울 없이 입력하려면 [수동]을 켜고 중량을 직접 입력하세요.",
            )
            return None
        if f.status == "OL" or f.weight is None:
            QMessageBox.warning(
                self, "과부하 (OL)",
                "과부하(OL) 상태에서는 계량할 수 없습니다. 차량/화물을 내린 뒤 다시 시도하세요.",
            )
            return None
        if f.status == "ST":
            return f
        if f.status == "US" and getattr(self, "allow_unstable", True):
            # 환경설정 '불안정(US) 상태에서도 계량 허용' 이 켜져 있으면 그대로 반환한다.
            # 저장 안내 메시지에 '불안정 중량으로 저장됨' 이 붙는다.
            return f
        QMessageBox.warning(
            self, "중량 불안정 (US)",
            "중량이 아직 안정(ST)되지 않았습니다.\n"
            "LED 판 아래 안정 표시가 초록(안정)이 된 뒤 계량하세요.\n\n"
            "(환경설정의 '불안정(US) 상태에서도 계량 허용'을 켜면 US 상태에서도 계량됩니다)",
        )
        return None

    def _source_weight(self, which: str) -> Optional[tuple]:
        """계량할 중량과 단위 — 수동이면 입력 칸, 아니면 CI-200 ST 프레임."""
        if self.manual_btn.isChecked():
            edit = self.first_weight_edit if which == "first" else self.second_weight_edit
            raw = (edit.text() or "").strip()
            v = _parse_number(raw)
            if raw in ("", "--", "-", "1회") or v is None or v < 0:
                QMessageBox.warning(
                    self, "수동 중량 입력",
                    f"{'1차' if which == 'first' else '2차'} 중량 칸에 0 이상의 숫자를 입력하세요.\n"
                    "(수동 입력이 켜져 있습니다)",
                )
                edit.setFocus()
                edit.selectAll()
                return None
            rec = self._current_record
            unit = (rec.get("unit") if rec and rec.get("unit") else None) \
                or self.db.get_setting("unit") or "kg"
            self._last_source_unstable = False
            return float(v), unit
        frame = self._stable_frame_or_warn()
        if frame is None:
            self._last_source_unstable = False
            return None
        self._last_source_unstable = (frame.status == "US")
        return float(frame.weight), (frame.unit or self.db.get_setting("unit") or "kg")

    def _require_pink_fields(self) -> bool:
        """분홍색 칸(차량 번호·품명·거래처)이 모두 채워졌는지 확인한다."""
        checks = (
            ("차량번호", self.vehicle_edit),
            ("품명", self.item_edit),
            ("거래처", self.customer_edit),
        )
        for name, widget in checks:
            if not widget.text().strip():
                QMessageBox.warning(self, name, f"{name}을(를) 입력하세요.")
                widget.setFocus()
                widget.selectAll()
                return False
        return True

    # ================================================================== #
    # 계량 처리 — 1차 저장 / 2차 완료 / 1회 완료
    # ================================================================== #
    def _do_save_first(self) -> None:
        """1차(공차) 계량 저장 — 차량 번호·품명·거래처(분홍) 필수."""
        if not self._require_pink_fields():
            return
        src = self._source_weight("first")
        if src is None:
            return
        weight, unit = src
        fields = self._form_fields()
        loss = self._loss_kg_value()
        if loss is None:
            QMessageBox.warning(self, "감량(kg)", "감량(kg)은 0 이상의 숫자로 입력하세요.")
            self.loss_kg_edit.setFocus()
            return

        existing = self.db.find_waiting_by_vehicle(fields["vehicle_no"])
        if existing is not None:
            ans = QMessageBox.question(
                self, "미출차 기록 있음",
                f"차량 {fields['vehicle_no']} 의 1차 대기 기록이 이미 있습니다.\n\n"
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
                self._notify(
                    f"2차 대기로 전환 — {existing['weigh_no']} · {existing['vehicle_no']} · [계량(F8)]",
                    5000,
                )
                return

        rid = self.db.save_first_weighing(
            fields["vehicle_no"], float(weight),
            customer=fields["customer"], item=fields["item"],
            driver=fields["driver"], site=fields["site"], note=fields["note"],
            loss_kg=float(loss), unit_price=self._current_unit_price(),
            unit=unit, when=self._form_datetime(),
            company_affil=fields["company_affil"], manager=fields["manager"],
            passengers=fields["passengers"], direction=fields["direction"],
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
        msg = (
            f"1차 계량 저장: {rec['weigh_no']} · {rec['vehicle_no']} · "
            f"{_fmt_weight_trim(rec['first_weight'])} {rec['unit']} — 2차 대기. "
            "출차 후 [2차(F6)] → [계량(F8)]"
        )
        if self._last_source_unstable:
            msg += " · 불안정 중량으로 저장됨"
        self._notify(msg, 8000)

    def _find_target_waiting(self) -> Optional[Dict[str, Any]]:
        """2차 계량 대상: 폼의 차량번호로 우선 찾고, 없으면 선택된 1차 대기 기록."""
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
                    self, "대기 차량 없음",
                    "1차 계량 후 대기 중인 차량이 없습니다.\n"
                    "먼저 [1차(F5)] → [계량(F8)]로 1차 계량을 저장하세요.",
                )
            else:
                QMessageBox.warning(
                    self, "차량 선택",
                    "2차 계량할 차량을 특정할 수 없습니다.\n\n"
                    "「1차 계량」 표에서 차량을 클릭하거나, 차량 번호를 정확히 입력하세요.",
                )
                self.waiting_table.setFocus()
            return
        src = self._source_weight("second")
        if src is None:
            return
        second, unit = src
        loss = self._loss_kg_value()
        if loss is None:
            QMessageBox.warning(self, "감량(kg)", "감량(kg)은 0 이상의 숫자로 입력하세요.")
            self.loss_kg_edit.setFocus()
            return
        second = float(second)
        rec_unit = rec.get("unit") or "kg"
        if unit and unit != rec_unit:
            try:
                second = convert_weight(second, unit, rec_unit)
            except ValueError as exc:
                QMessageBox.warning(self, "단위 오류", str(exc))
                return

        fields = self._form_fields()
        updated = self.db.complete_second_weighing(
            int(rec["id"]), second, loss_kg=float(loss),
            note=fields["note"] if fields["note"] else None,
            unit_price=(self._current_unit_price() if self.show_price else 0.0),
            manager=fields["manager"], passengers=fields["passengers"],
            direction=fields["direction"],
            when=self._form_datetime(),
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
            f"(감량 {_fmt_weight_trim(updated.get('loss_weight'))} kg)"
        )
        if printed is True:
            msg += " — 계량증명서 자동 출력"
        elif printed is False:
            msg += " — 기본 프린터 없음, [전표(P)]로 인쇄하세요"
        if self._last_source_unstable:
            msg += " · 불안정 중량으로 저장됨"
        self._notify(msg, 10000)

    def _do_single_complete(self) -> None:
        """1회(F7) 계량 완료 — 수동이면 입력한 중량, 아니면 CI-200 안정 중량으로 한 번에 완료."""
        if not self._require_pink_fields():
            return
        loss = self._loss_kg_value()
        if loss is None:
            QMessageBox.warning(self, "감량(kg)", "감량(kg)은 0 이상의 숫자로 입력하세요.")
            self.loss_kg_edit.setFocus()
            return
        fields = self._form_fields()
        price = self._current_unit_price()
        unit = self.db.get_setting("unit") or "kg"
        manual = self.manual_btn.isChecked()

        if manual:
            self._last_source_unstable = False
            raw1 = (self.first_weight_edit.text() or "").strip()
            w1 = _parse_number(raw1)
            if raw1 in ("", "--", "-", "1회") or w1 is None or w1 < 0:
                QMessageBox.warning(self, "1차 중량", "1차 중량 칸에 0 이상의 숫자를 입력하세요.")
                self.first_weight_edit.setFocus()
                self.first_weight_edit.selectAll()
                return
            raw2 = (self.second_weight_edit.text() or "").strip()
            if raw2 in ("", "--", "-", "1회", "0"):
                w2 = 0.0
            else:
                w2 = _parse_number(raw2)
                if w2 is None or w2 < 0:
                    QMessageBox.warning(self, "2차 중량", "2차 중량 칸에 0 이상의 숫자를 입력하세요.")
                    self.second_weight_edit.setFocus()
                    self.second_weight_edit.selectAll()
                    return
            if w2 > 0:
                rid = self.db.save_manual_weighing(
                    fields["vehicle_no"], float(w1), float(w2),
                    customer=fields["customer"], item=fields["item"],
                    driver=fields["driver"], site=fields["site"], note=fields["note"],
                    loss_kg=float(loss), unit_price=price, unit=unit,
                    when=self._form_datetime(),
                    company_affil=fields["company_affil"], manager=fields["manager"],
                    passengers=fields["passengers"], direction=fields["direction"],
                )
            else:
                rid = self.db.save_single_weighing(
                    fields["vehicle_no"], float(w1),
                    customer=fields["customer"], item=fields["item"],
                    driver=fields["driver"], site=fields["site"], note=fields["note"],
                    loss_kg=float(loss), unit_price=price, unit=unit,
                    when=self._form_datetime(),
                    company_affil=fields["company_affil"], manager=fields["manager"],
                    passengers=fields["passengers"], direction=fields["direction"],
                )
        else:
            frame = self._stable_frame_or_warn()
            if frame is None:
                self._last_source_unstable = False
                return
            self._last_source_unstable = (frame.status == "US")
            w1 = float(frame.weight)
            unit = frame.unit or unit
            rid = self.db.save_single_weighing(
                fields["vehicle_no"], float(w1),
                customer=fields["customer"], item=fields["item"],
                driver=fields["driver"], site=fields["site"], note=fields["note"],
                loss_kg=float(loss), unit_price=price, unit=unit,
                when=self._form_datetime(),
                company_affil=fields["company_affil"], manager=fields["manager"],
                passengers=fields["passengers"], direction=fields["direction"],
            )
        rec = self.db.get(rid)
        self._selected_waiting_id = None
        self._current_record = rec
        self._fill_form_from_record(rec)
        self._set_mode(self._mode_after_complete())
        self.refresh_waiting()
        self.refresh_done()
        self._refresh_completers()
        self._on_report_search(silent=True)
        self._sync_form()

        printed = self._auto_print_slip(rec)
        msg = (
            f"1회 계량 완료: {rec['weigh_no']} · {rec['vehicle_no']} · "
            f"실중량 {_fmt_weight_trim(rec['net_weight'])} {rec['unit']} "
            f"(감량 {_fmt_weight_trim(rec.get('loss_weight'))} kg)"
        )
        if printed is True:
            msg += " — 계량증명서 자동 출력"
        elif printed is False:
            msg += " — 기본 프린터 없음, [전표(P)]로 인쇄하세요"
        if self._last_source_unstable:
            msg += " · 불안정 중량으로 저장됨"
        self._notify(msg, 10000)

    def _auto_print_slip(self, rec: Dict[str, Any]) -> Optional[bool]:
        """auto_print 설정이 켜져 있으면 기본 프린터로 계량증명서를 바로 인쇄한다."""
        if not getattr(self, "auto_print", True):
            return None
        try:
            html, fmt = self._build_ticket(rec)
            return exporter.print_html_silent(html, fmt)
        except Exception:
            return False

    # 이전 이름 호환용
    def _on_save_first(self) -> None:
        self._do_save_first()

    def _on_complete_second(self) -> None:
        self._do_complete_second()

    def _on_single_shot(self) -> None:
        self._do_single_complete()

    # ================================================================== #
    # 좌측 상단 「1차 계량」 표 (1차 저장 후 대기)
    # ================================================================== #
    def _update_markers(self, table: QTableWidget) -> None:
        """행 머리글의 ▶ 표시를 현재 선택 행에만 둔다."""
        sel_rows = set()
        try:
            if table.selectionModel() is not None:
                for idx in table.selectionModel().selectedRows():
                    sel_rows.add(idx.row())
        except Exception:
            pass
        for i in range(table.rowCount()):
            it = table.verticalHeaderItem(i)
            if it is None:
                it = QTableWidgetItem("")
                table.setVerticalHeaderItem(i, it)
            it.setText("▶" if i in sel_rows else "")

    def refresh_waiting(self) -> None:
        rows = self.db.get_waiting()
        table = self.waiting_table
        table.blockSignals(True)
        table.setRowCount(0)
        for r in rows:
            i = table.rowCount()
            table.insertRow(i)
            values = [
                _day(r.get("first_time") or r.get("created_at")),
                _hms(r.get("first_time")),
                r.get("vehicle_no") or "",
                _fmt_weight_trim(r.get("first_weight")),
                str(int(r.get("passengers") or 0)),
            ]
            for c, v in enumerate(values):
                item = QTableWidgetItem(str(v))
                item.setData(Qt.ItemDataRole.UserRole, r["id"])
                if c in (0, 1, 2, 4):
                    item.setTextAlignment(Qt.AlignmentFlag.AlignCenter)
                elif c == 3:
                    item.setTextAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
                if c == 2:
                    f = item.font()
                    f.setBold(True)
                    item.setFont(f)
                    item.setToolTip(
                        f"{r.get('weigh_no', '')} · {_day(r.get('first_time'))} "
                        f"{_hms(r.get('first_time'))}"
                        + (f" · 기사 {r.get('driver')}" if r.get("driver") else "")
                    )
                table.setItem(i, c, item)
        table.blockSignals(False)

        if self._selected_waiting_id is not None:
            cur = self.db.get(self._selected_waiting_id)
            if cur is None or cur["status"] != STATUS_WAITING:
                self._selected_waiting_id = None
        selected_row = -1
        if self._selected_waiting_id is not None:
            for i in range(table.rowCount()):
                it = table.item(i, 0)
                if it is not None and int(it.data(Qt.ItemDataRole.UserRole)) == self._selected_waiting_id:
                    table.selectRow(i)
                    selected_row = i
                    break
        table.blockSignals(True)
        self._update_markers(table)
        table.blockSignals(False)
        if selected_row < 0:
            self._update_markers(table)

    def _on_waiting_clicked(self, row: int, _col: int) -> None:
        item = self.waiting_table.item(row, 0)
        if item is None:
            return
        if self.waiting_table.currentRow() != row or not self.waiting_table.selectedItems():
            self.waiting_table.selectRow(row)
        rid = item.data(Qt.ItemDataRole.UserRole)
        rec = self.db.get(int(rid))
        if rec is None:
            return
        self._selected_waiting_id = int(rec["id"])
        self._current_record = rec
        self.done_table.clearSelection()
        if hasattr(self, "report_table"):
            self.report_table.clearSelection()
        self._fill_form_from_record(rec)
        self._set_mode(MODE_SECOND)
        self._sync_form()
        self._notify(
            f"{rec['weigh_no']} · {rec['vehicle_no']} 선택 — 2차 대기. "
            "중량이 안정(ST)되면 [계량(F8)]", 6000,
        )

    def _selected_waiting_from_table(self) -> Optional[int]:
        items = self.waiting_table.selectedItems()
        if not items:
            return None
        it = self.waiting_table.item(items[0].row(), 0)
        if it is None:
            return None
        return int(it.data(Qt.ItemDataRole.UserRole))

    def _on_delete_first(self) -> None:
        """[1차삭제] — 선택한 1차 계량 대기 기록을 확인 후 삭제한다."""
        rid = self._selected_waiting_from_table()
        if rid is None:
            QMessageBox.information(self, "1차삭제", "삭제할 1차 계량 기록을 「1차 계량」 표에서 먼저 선택하세요.")
            return
        rec = self.db.get(rid)
        if rec is None:
            return
        ans = QMessageBox.question(
            self, "1차삭제",
            f"1차 계량 기록 {rec['weigh_no']} ({rec['vehicle_no']}) 을(를) 삭제할까요?\n"
            "삭제하면 되돌릴 수 없습니다.",
            QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
            QMessageBox.StandardButton.No,
        )
        if ans != QMessageBox.StandardButton.Yes:
            return
        self.db.delete_record(rid)
        if self._current_record is not None and int(self._current_record.get("id", -1)) == int(rid):
            self._current_record = None
            self._selected_waiting_id = None
            self._clear_form(silent=True)
        self.refresh_waiting()
        self.refresh_done()
        self._on_report_search(silent=True)
        self._notify(f"1차 계량 기록 {rec['weigh_no']} 삭제됨", 4000)

    def _on_edit_waiting(self) -> None:
        rid = self._selected_waiting_from_table()
        if rid is None:
            QMessageBox.information(self, "차량정보 수정", "수정할 1차 계량 기록을 표에서 먼저 선택하세요.")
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
        self._notify(f"차량정보 수정 저장: {updated['weigh_no']} · {updated['vehicle_no']}", 5000)

    # ================================================================== #
    # 좌측 하단 「계량 완료」 표
    # ================================================================== #
    def refresh_done(self) -> None:
        today = datetime.now().strftime("%Y-%m-%d")
        rows = self.db.search_done(date_from=today, date_to=today)
        self._done_rows = rows
        self._populate_done_table(self.done_table, rows)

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
            t2 = r.get("second_time") or r.get("first_time") or ""
            if single:
                w2 = "1회"
            elif r.get("second_weight") is not None:
                w2 = _fmt_weight_trim(r.get("second_weight"))
            else:
                w2 = "-"
            values = [
                _hms(t2) if t2 else "-",
                str(_seq_of(r) or (idx + 1)),
                r.get("vehicle_no") or "",
                _fmt_weight_trim(r.get("first_weight")),
                w2,
                _fmt_weight_trim(r.get("net_weight")),
            ]
            if show:
                values.append(_fmt_weight_trim(r.get("unit_price") or 0))
                values.append(f"{int(r.get('amount') or 0):,}")
            for c, v in enumerate(values):
                item = QTableWidgetItem(str(v))
                item.setData(Qt.ItemDataRole.UserRole, r["id"])
                if c in (0, 1, 2):
                    item.setTextAlignment(Qt.AlignmentFlag.AlignCenter)
                else:
                    item.setTextAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
                if c == 2:
                    f = item.font()
                    f.setBold(True)
                    item.setFont(f)
                    item.setToolTip(f"{r.get('weigh_no', '')} · {_day(t2)} {_hms(t2)}")
                table.setItem(i, c, item)
            table.setVerticalHeaderItem(i, QTableWidgetItem(""))
        table.blockSignals(False)
        self._update_markers(table)

    def _on_done_clicked(self, row: int, _col: int) -> None:
        item = self.done_table.item(row, 0)
        if item is None:
            return
        if self.done_table.currentRow() != row or not self.done_table.selectedItems():
            self.done_table.selectRow(row)
        rid = int(item.data(Qt.ItemDataRole.UserRole))
        rec = self.db.get(rid)
        if rec is None:
            return
        self._current_record = rec
        self._selected_waiting_id = None
        self.waiting_table.clearSelection()
        if hasattr(self, "report_table"):
            self.report_table.clearSelection()
        self._fill_form_from_record(rec)
        self._sync_form()
        self._notify(
            f"{rec['weigh_no']} 선택 — [전표(P)]로 인쇄, [2차->1차]로 대기 되돌리기. "
            "행을 두 번 누르면 수정합니다."
        )

    def _on_done_double_clicked(self, row: int, col: int) -> None:
        self.done_table.selectRow(row)
        self._on_done_clicked(row, col)
        self._on_edit_done()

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
            QMessageBox.information(self, "차량정보 수정", "수정할 완료 기록을 「계량 완료」 표에서 먼저 선택하세요.")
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
        self._notify(
            f"차량정보 수정 저장: {updated['weigh_no']} · "
            f"실중량 {_fmt_weight_trim(updated['net_weight'])} {updated['unit']}", 5000,
        )
        return updated

    def _on_delete_done(self) -> None:
        rid = self._selected_done_id()
        if rid is None:
            QMessageBox.information(self, "삭제", "삭제할 완료 기록을 「계량 완료」 표에서 먼저 선택하세요.")
            return
        rec = self.db.get(rid)
        if rec is None:
            return
        ans = QMessageBox.question(
            self, "계량 삭제",
            f"완료 기록 {rec['weigh_no']} ({rec['vehicle_no']}) 을(를) 삭제할까요?\n"
            "삭제하면 되돌릴 수 없습니다.",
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
            self._notify(f"기록 {rec['weigh_no']} 삭제됨", 4000)
        return ok

    def _on_revert_to_first(self) -> None:
        """[2차->1차] — 선택한 완료 기록을 1차 계량 대기 상태로 되돌린다."""
        rid = self._selected_done_id()
        if rid is None:
            QMessageBox.information(
                self, "2차->1차",
                "되돌릴 완료 기록을 「계량 완료」 표에서 먼저 선택하세요.",
            )
            return
        rec = self.db.get(rid)
        if rec is None or rec.get("status") != STATUS_DONE:
            return
        ans = QMessageBox.question(
            self, "2차->1차",
            f"완료 기록 {rec['weigh_no']} ({rec['vehicle_no']}) 을(를) 1차 계량 대기 상태로 되돌릴까요?\n\n"
            f"2차 중량 {_fmt_weight_trim(rec.get('second_weight') or 0)} 과 실중량이 지워지고, "
            "「1차 계량」 표로 돌아갑니다.",
            QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
            QMessageBox.StandardButton.No,
        )
        if ans != QMessageBox.StandardButton.Yes:
            return
        updated = self.db.reopen_record(rid)
        self._selected_waiting_id = int(updated["id"])
        self._current_record = updated
        self._fill_form_from_record(updated)
        self._set_mode(MODE_SECOND)
        self.refresh_waiting()
        self.refresh_done()
        self._on_report_search(silent=True)
        self._sync_form()
        self._notify(
            f"2차->1차 되돌림: {updated['weigh_no']} · {updated['vehicle_no']} — 2차 대기", 6000,
        )

    # ================================================================== #
    # 배차선택 / 차량등록에서 폼 채우기
    # ================================================================== #
    def _apply_vehicle_fields(self, v: Dict[str, Any]) -> None:
        self.vehicle_edit.setText(v.get("plate") or v.get("vehicle_no") or "")
        self.company_edit.setText(v.get("company_affil") or "")
        self.customer_edit.setText(v.get("customer") or "")
        self.item_edit.setText(v.get("item") or "")
        self.driver_edit.setText(v.get("driver") or "")
        self.manager_combo.setCurrentText(v.get("manager") or "")
        self.passengers_edit.setText(str(int(v.get("passengers") or 0)))
        d = v.get("direction") or "입고"
        self.direction_combo.setCurrentText(d if d in DIRECTIONS else "입고")
        if self.manual_btn.isChecked():
            tare = float(v.get("tare_weight") or 0)
            if tare > 0:
                self.first_weight_edit.setText(_fmt_weight_trim(tare))

    def _apply_vehicle_record(self, v: Dict[str, Any]) -> None:
        """배차선택에서 고른 등록 차량을 폼에 채운다. 1차 대기 기록이 있으면 2차 대상으로 잡는다."""
        plate = v.get("plate") or ""
        waiting = self.db.find_waiting_by_vehicle(plate) if plate else None
        if waiting is not None:
            self._selected_waiting_id = int(waiting["id"])
            self._current_record = waiting
            self.done_table.clearSelection()
            self._fill_form_from_record(waiting)
            self._set_mode(MODE_SECOND)
            self._sync_form()
            self._notify(
                f"배차선택: {waiting['weigh_no']} · {waiting['vehicle_no']} — 2차 대기", 6000,
            )
            return
        self._selected_waiting_id = None
        self._current_record = None
        self.done_table.clearSelection()
        self._syncing = True
        try:
            self._apply_vehicle_fields(v)
        finally:
            self._syncing = False
        self._set_mode(MODE_FIRST)
        self._sync_form()
        self._notify(f"배차선택: {plate} 차량 정보를 채웠습니다 — [계량(F8)]", 6000)

    def _on_dispatch(self) -> None:
        """[배차선택] — 등록 차량 / 1차 대기 차량 고르기 대화상자."""
        dlg = _DispatchDialog(self.db, self)
        if dlg.exec() != QDialog.DialogCode.Accepted:
            return
        if dlg.result_kind == "vehicle" and isinstance(dlg.result_value, dict):
            self._apply_vehicle_record(dlg.result_value)
        elif dlg.result_kind == "waiting" and dlg.result_value is not None:
            rec = self.db.get(int(dlg.result_value))
            if rec is None:
                return
            self._selected_waiting_id = int(rec["id"])
            self._current_record = rec
            self.done_table.clearSelection()
            self._fill_form_from_record(rec)
            self._set_mode(MODE_SECOND)
            self._sync_form()
            self._notify(f"배차선택: {rec['weigh_no']} · {rec['vehicle_no']} — 2차 대기", 6000)

    # ================================================================== #
    # 보고서 / 기간조회 / 엑셀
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
            text = f"완료 {totals['count']}건  ·  실중량 합계 {_fmt_weight_trim(totals['net_weight'])} kg"
            if self.show_price:
                text += f"  ·  금액 합계 {int(totals.get('amount') or 0):,} 원"
            text += f"  ({date_from} ~ {date_to})"
            self.summary_label.setText(text)
        else:
            self.summary_label.setText(f"검색 결과가 없습니다. ({date_from} ~ {date_to})")
        if not silent:
            self._notify(f"보고서 검색: 완료 내역 {len(rows)}건", 3000)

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
        self._notify(
            f"{rec['weigh_no']} 선택 — [선택 계량표 인쇄 / 미리보기] 또는 P 로 재인쇄할 수 있습니다."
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
        except Exception as exc:  # pragma: no cover
            QMessageBox.critical(self, "엑셀 저장 실패", f"엑셀 파일을 저장하지 못했습니다.\n\n{exc}")
            return
        self._notify(f"엑셀 저장 완료: {path}", 8000)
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
    # 인쇄 / PDF (전표(P) · 계근표 미리보기 / PDF)
    # ================================================================== #
    def _current_print_format(self) -> str:
        if hasattr(self, "print_format_combo") and self.print_format_combo.count() > 0:
            data = self.print_format_combo.currentData()
            if data:
                return data
        return self.db.get_setting("print_format") or "A4_3"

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
        self._notify(f"인쇄 양식을 {PRINT_FORMAT_LABELS.get(fmt, fmt)} 양식으로 바꿨습니다.", 3000)

    def _require_current_record(self) -> Optional[Dict[str, Any]]:
        rec = self._current_record
        if rec is None:
            QMessageBox.information(
                self, "전표 출력",
                "출력할 기록이 없습니다.\n\n계량을 저장하거나, 「1차 계량」 / 「계량 완료」 표에서 "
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
        self._notify(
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
        self._notify(f"PDF 저장 완료: {path}", 8000)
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
            self.set_allow_unstable.setChecked(self._bool_setting("allow_unstable", True))
            self.set_vehicle_popup.setChecked(self._bool_setting("vehicle_popup_enabled", True))

            i = self.print_format_combo.findData(fmt)
            self.print_format_combo.blockSignals(True)
            self.print_format_combo.setCurrentIndex(i if i >= 0 else 0)
            self.print_format_combo.blockSignals(False)
        finally:
            self._settings_loading = False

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
            "allow_unstable": "1" if self.set_allow_unstable.isChecked() else "0",
            "vehicle_popup_enabled": "1" if self.set_vehicle_popup.isChecked() else "0",
        }
        old_unit = self.db.get_setting("unit")
        old_show = self.show_price
        old_allow_unstable = self.allow_unstable
        old_popup = self.vehicle_popup_enabled
        self.db.set_settings(values)
        self._apply_settings_flags()
        if old_popup and not self.vehicle_popup_enabled:
            comp = getattr(self, "vehicle_completer", None)
            if comp is not None:
                comp.popup().hide()
        if old_allow_unstable != self.allow_unstable:
            self._notify(
                "불안정(US) 중량 계량을 " + ("허용했습니다." if self.allow_unstable else "막았습니다 (안정 ST만 계량)."),
                4000,
            )
        elif old_popup != self.vehicle_popup_enabled:
            self._notify(
                "차량번호 클릭 목록 표시를 " + ("켰습니다." if self.vehicle_popup_enabled else "껐습니다."),
                4000,
            )
        self._refresh_ports()
        fmt = values["print_format"]
        i = self.print_format_combo.findData(fmt)
        self.print_format_combo.blockSignals(True)
        self.print_format_combo.setCurrentIndex(i if i >= 0 else 0)
        self.print_format_combo.blockSignals(False)
        if old_show != self.show_price:
            self._apply_show_price(refresh=True)
        if old_unit != values["unit"]:
            self._notify(
                f"기본 계량 단위가 {values['unit']} 로 바뀌었습니다. "
                "새 계량부터 적용됩니다 (이전 기록은 저장 당시 단위 유지).", 6000,
            )
        elif old_show != self.show_price:
            self._notify(
                "단가·금액 표시를 " + ("켰습니다." if self.show_price else "껐습니다."), 4000,
            )
        else:
            self._notify("환경설정을 저장했습니다.", 4000)
        self._sync_form()
        QMessageBox.information(self, "설정 저장", "환경설정을 저장했습니다.")

    def _apply_show_price(self, refresh: bool = True) -> None:
        """show_price 설정에 맞춰 단가·금액 칸과 표 열을 보이거나 숨긴다."""
        show = bool(self.show_price)
        for w in getattr(self, "price_widgets", []):
            w.setVisible(show)
        for table in (getattr(self, "done_table", None), getattr(self, "report_table", None)):
            if table is not None:
                self._configure_done_table(table)
        if refresh:
            self.refresh_done()
            self._on_report_search(silent=True)
        self._recalc_preview()

    # ================================================================== #
    # 시계 · 종료
    # ================================================================== #
    def _update_clock(self) -> None:
        now = datetime.now()
        if hasattr(self, "led_bar"):
            self.led_bar.set_clock(now.strftime("%m-%d %H:%M:%S"))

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
    "done_headers", "MODE_FIRST", "MODE_SECOND", "MODE_SINGLE",
    "_EditDialog", "_VehicleDialog", "_DispatchDialog",
]
