# -*- coding: utf-8 -*-
"""화면 부품 — 3단 중량판 · 맨 아래 검정 LED 판(7세그먼트) · 통신/시뮬레이터 바.

구성
----
- format_led_weight() : CI-200 중량 -> LED 표시 문자열(2,510)
- WeightBar           : 「1차 중량」/「2차 중량」/「실 중량」 한 줄 (파란 라벨 + 크림색 숫자 상자)
- SevenSegment        : 빨간 LED 7세그먼트 숫자판 (QPainter 로 직접 그림)
- TruckIcon           : 미니 트럭 그림 (QPainter)
- LedWeightBar        : 맨 아래 검정 띠 — 노란 「중량」 + 빨간 실시간 중량 + 시계/상태/트럭
- CommBar             : 통신 설정 대화상자에 들어가는 COM 포트·속도·연결·시뮬레이터 조작부
"""

from __future__ import annotations

from decimal import Decimal
from typing import Dict, Optional

from PySide6.QtCore import QPointF, QRectF, Qt, QTimer
from PySide6.QtGui import QColor, QFont, QPainter, QPen
from PySide6.QtWidgets import (
    QComboBox, QFrame, QHBoxLayout, QLabel, QLineEdit, QPushButton,
    QSizePolicy, QVBoxLayout, QWidget,
)

from ci200_protocol import BAUDRATE_TABLE, CI200Frame, list_serial_ports

SIM_TARGETS = ["0", "1,000", "5,000", "10,000", "15,000", "20,000", "25,000", "40,000", "60,000"]

LED_RED = "#ff1a1a"
LED_RED_DIM = "#3a0a0a"
LED_TIME_RED = "#c82020"
LED_TIME_DIM = "#2a0808"


def format_led_weight(weight) -> str:
    """CI-200 중량을 LED 표시 문자열로: 정수면 정수(2,510), 아니면 소수 1자리(2,510.5)."""
    if weight is None:
        return "0"
    try:
        d = Decimal(str(weight))
    except Exception:
        return str(weight)
    if d == d.to_integral_value():
        return f"{d:,.0f}"
    return f"{d:,.1f}"


# --------------------------------------------------------------------------- #
# 7세그먼트 숫자판
# --------------------------------------------------------------------------- #
_SEGMENTS = {
    "0": "abcdef",
    "1": "bc",
    "2": "abged",
    "3": "abgcd",
    "4": "fgbc",
    "5": "afgcd",
    "6": "afgedc",
    "7": "abc",
    "8": "abcdefg",
    "9": "abfgcd",
    "-": "g",
    "_": "d",
    " ": "",
}


class SevenSegment(QWidget):
    """빨간 7세그먼트 LED 숫자판 — 숫자·쉼표·하이픈·콜론을 QPainter 로 그린다."""

    def __init__(self, parent: Optional[QWidget] = None, *, digit_height: int = 60,
                 color: str = LED_RED, off_color: str = LED_RED_DIM):
        super().__init__(parent)
        self._text = "0"
        self._digit_height = int(digit_height)
        self._color = QColor(color)
        self._off_color = QColor(off_color)
        self.setMinimumHeight(self._digit_height + 6)
        self.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Expanding)

    # ---- 값 ---------------------------------------------------------------
    def set_text(self, text: str) -> None:
        text = "" if text is None else str(text)
        if text == self._text:
            return
        self._text = text
        self.update()

    def text(self) -> str:
        return self._text

    # ---- 그리기 -----------------------------------------------------------
    def _cell_w(self, h: float) -> float:
        return h * 0.56

    def _layout(self, text: str, h: float) -> tuple[list, float]:
        """각 글자의 (kind, x, width) 목록과 전체 너비."""
        gap = h * 0.12
        cell_w = self._cell_w(h)
        items = []
        x = 0.0
        for ch in text:
            if ch in _SEGMENTS:
                w = cell_w
                items.append(("digit", ch, x, w))
            elif ch == ",":
                w = cell_w * 0.30
                items.append(("comma", ch, x, w))
            elif ch == ":":
                w = cell_w * 0.32
                items.append(("colon", ch, x, w))
            elif ch == ".":
                w = cell_w * 0.30
                items.append(("dot", ch, x, w))
            else:
                w = cell_w
                items.append(("digit", " ", x, w))
            x += w + gap
        total = max(0.0, x - gap)
        return items, total

    def paintEvent(self, event):  # noqa: N802 (Qt 이름)
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing, True)
        w = self.width()
        h_box = self.height()
        h = min(float(self._digit_height), max(8.0, h_box - 6.0))
        items, total = self._layout(self._text or " ", h)
        if total > w:
            # 넘치면 전체를 줄인다
            scale = w / total if total > 0 else 1.0
            h *= scale
            items, total = self._layout(self._text or " ", h)
        x0 = max(0.0, w - total - 2.0)      # 오른쪽 정렬
        y0 = (h_box - h) / 2.0
        t = max(1.6, h * 0.115)             # 세그먼트 두께

        for kind, ch, ix, cw in items:
            x = x0 + ix
            if kind == "digit":
                self._draw_digit(p, ch, x, y0, cw, h, t)
            elif kind == "colon":
                r = max(1.4, t * 0.72)
                p.setBrush(self._color)
                p.setPen(Qt.PenStyle.NoPen)
                cx = x + cw / 2.0
                p.drawEllipse(QPointF(cx, y0 + h * 0.30), r, r)
                p.drawEllipse(QPointF(cx, y0 + h * 0.72), r, r)
            elif kind == "comma":
                r = max(1.4, t * 0.72)
                p.setBrush(self._color)
                p.setPen(Qt.PenStyle.NoPen)
                p.drawEllipse(QPointF(x + cw * 0.35, y0 + h * 0.92), r, r)
            elif kind == "dot":
                r = max(1.4, t * 0.72)
                p.setBrush(self._color)
                p.setPen(Qt.PenStyle.NoPen)
                p.drawEllipse(QPointF(x + cw * 0.35, y0 + h * 0.90), r, r)
        p.end()

    def _draw_digit(self, p: QPainter, ch: str, x: float, y: float,
                    cw: float, h: float, t: float) -> None:
        on = _SEGMENTS.get(ch, "")
        # 세그먼트 좌표
        xl = x + t * 0.55
        xr = x + cw - t * 0.55
        xm = x + cw / 2.0
        yt = y + t * 0.55
        ym = y + h / 2.0
        yb = y + h - t * 0.55
        segs = {
            "a": ((xl + t * 0.5, yt), (xr - t * 0.5, yt)),
            "g": ((xl + t * 0.5, ym), (xr - t * 0.5, ym)),
            "d": ((xl + t * 0.5, yb), (xr - t * 0.5, yb)),
            "f": ((xl, yt + t * 0.5), (xl, ym - t * 0.45)),
            "b": ((xr, yt + t * 0.5), (xr, ym - t * 0.45)),
            "e": ((xl, ym + t * 0.45), (xl, yb - t * 0.5)),
            "c": ((xr, ym + t * 0.45), (xr, yb - t * 0.5)),
        }
        for name, (p1, p2) in segs.items():
            color = self._color if name in on else self._off_color
            pen = QPen(color)
            pen.setWidthF(max(1.5, t))
            pen.setCapStyle(Qt.PenCapStyle.RoundCap)
            p.setPen(pen)
            p.drawLine(QPointF(*p1), QPointF(*p2))


# --------------------------------------------------------------------------- #
# 미니 트럭 그림
# --------------------------------------------------------------------------- #
class TruckIcon(QWidget):
    """LED 판 오른쪽의 작은 트럭 그림."""

    def __init__(self, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.setFixedSize(48, 28)

    def paintEvent(self, event):  # noqa: N802
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing, True)
        w, h = self.width(), self.height()
        # 짐칸 (분홍빛 도는 살구색 — 사진의 작은 트럭 느낌)
        body = QColor("#e8b070")
        dark = QColor("#8a5a10")
        p.setPen(QPen(dark, 1))
        p.setBrush(body)
        p.drawRect(QRectF(2, 5, w * 0.58, h * 0.55))
        # 운전석
        p.drawRect(QRectF(w * 0.60, 9, w * 0.30, h * 0.40 - 1))
        # 앞유리
        p.setBrush(QColor("#3a5a7a"))
        p.drawRect(QRectF(w * 0.64, 11, w * 0.20, h * 0.20))
        # 바퀴
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(QColor("#1a1a1a"))
        r = h * 0.20
        p.drawEllipse(QPointF(w * 0.24, h - r - 1), r, r)
        p.drawEllipse(QPointF(w * 0.76, h - r - 1), r, r)
        p.setBrush(QColor("#c8c8c8"))
        r2 = r * 0.42
        p.drawEllipse(QPointF(w * 0.24, h - r - 1), r2, r2)
        p.drawEllipse(QPointF(w * 0.76, h - r - 1), r2, r2)
        p.end()


# --------------------------------------------------------------------------- #
# 1차 중량 / 2차 중량 / 실 중량 한 줄
# --------------------------------------------------------------------------- #
class WeightBar(QFrame):
    """파란 라벨 + 크림색 큰 숫자 상자 + KG."""

    def __init__(self, title: str = "1차 중량", parent: Optional[QWidget] = None, *,
                 editable: bool = True):
        super().__init__(parent)
        self.setObjectName("weightBar")
        self._editable = bool(editable)
        self.setFixedHeight(44)

        row = QHBoxLayout(self)
        row.setContentsMargins(0, 0, 0, 0)
        row.setSpacing(4)

        self.label = QLabel(title)
        self.label.setObjectName("weightBarLabel")
        self.label.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.label.setFixedSize(106, 40)
        row.addWidget(self.label)

        self.readout = QFrame()
        self.readout.setObjectName("weightReadout")
        self.readout.setFixedHeight(40)
        rh = QHBoxLayout(self.readout)
        rh.setContentsMargins(0, 0, 4, 0)
        rh.setSpacing(0)

        self.weight_edit = QLineEdit("0")
        self.weight_edit.setObjectName("weightValue")
        self.weight_edit.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.weight_edit.setReadOnly(True)
        self.weight_edit.setFrame(False)
        self.weight_edit.setProperty("manual", "false")
        rh.addWidget(self.weight_edit, 1)

        self.unit_label = QLabel("KG")
        self.unit_label.setObjectName("weightUnit")
        self.unit_label.setAlignment(Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignVCenter)
        self.unit_label.setFixedWidth(42)
        rh.addWidget(self.unit_label, 0)

        row.addWidget(self.readout, 1)

    # 이전 이름 호환용
    @property
    def weight_label(self) -> QLineEdit:
        return self.weight_edit

    def set_title(self, text: str) -> None:
        self.label.setText(text)

    def set_value(self, text: str) -> None:
        self.weight_edit.setText(str(text))

    def value(self) -> str:
        return self.weight_edit.text()

    def set_editable(self, editable: bool) -> None:
        self._editable = bool(editable)
        self.weight_edit.setReadOnly(not editable)
        self.weight_edit.setProperty("manual", "true" if editable else "false")
        self.weight_edit.style().unpolish(self.weight_edit)
        self.weight_edit.style().polish(self.weight_edit)


# --------------------------------------------------------------------------- #
# 맨 아래 검정 LED 판
# --------------------------------------------------------------------------- #
class LedWeightBar(QFrame):
    """맨 아래 띠 — 노란 「중량」 + 빨간 대형 7세그먼트 + 시계/안정등/트럭."""

    STATE_TEXT = {"ST": "안정", "US": "불안정", "OL": "과부하", "OFF": "대기"}
    STATE_COLORS = {
        "ST": "#27c24c", "US": "#e0a020", "OL": "#d02020", "OFF": "#5a1a1a",
    }

    def __init__(self, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.setObjectName("ledBar")
        self.setFixedHeight(86)
        self.state_key = "OFF"
        self.connected = False
        self.mode_text = "CI-200"

        root = QHBoxLayout(self)
        root.setContentsMargins(6, 4, 8, 4)
        root.setSpacing(10)

        self.title_label = QLabel("중량")
        self.title_label.setObjectName("ledTitle")
        self.title_label.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.title_label.setFixedWidth(112)
        root.addWidget(self.title_label)

        self.display = SevenSegment(self, digit_height=68, color=LED_RED, off_color=LED_RED_DIM)
        self.display.setMinimumHeight(74)
        self.display.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Expanding)
        root.addWidget(self.display, 1)

        right = QFrame()
        right.setObjectName("ledRight")
        right.setFixedWidth(248)
        rv = QVBoxLayout(right)
        rv.setContentsMargins(3, 3, 3, 3)
        rv.setSpacing(3)

        time_box = QFrame()
        time_box.setObjectName("ledTimeBox")
        time_box.setFixedHeight(30)
        th = QHBoxLayout(time_box)
        th.setContentsMargins(4, 0, 4, 0)
        self.time_display = SevenSegment(
            time_box, digit_height=20, color=LED_TIME_RED, off_color=LED_TIME_DIM,
        )
        self.time_display.setMinimumHeight(24)
        self.time_display.set_text("01-01 00:00:00")
        th.addWidget(self.time_display, 1)
        rv.addWidget(time_box)

        status_box = QFrame()
        status_box.setObjectName("ledStatusBox")
        sh = QHBoxLayout(status_box)
        sh.setContentsMargins(5, 2, 4, 2)
        sh.setSpacing(6)

        left_col = QVBoxLayout()
        left_col.setContentsMargins(0, 0, 0, 0)
        left_col.setSpacing(3)
        self.mode_label = QLabel("CI-200")
        self.mode_label.setObjectName("ledMode")
        left_col.addWidget(self.mode_label)

        self.status_bar = QFrame()
        self.status_bar.setObjectName("stabBar")
        self.status_bar.setFixedHeight(5)
        self.status_bar.setMinimumWidth(120)
        self.status_bar.setStyleSheet("background:#5a1a1a; border:1px solid #5a1a1a;")
        left_col.addWidget(self.status_bar)

        self.state_label = QLabel("대기")
        self.state_label.setObjectName("ledMode")
        self.state_label.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignBottom)
        sh.addLayout(left_col, 1)
        sh.addWidget(self.state_label, 0, Qt.AlignmentFlag.AlignBottom)

        self.truck = TruckIcon()
        sh.addWidget(self.truck, 0, Qt.AlignmentFlag.AlignVCenter)
        rv.addWidget(status_box, 1)

        root.addWidget(right, 0)

    # ---- 값 ------------------------------------------------------------
    def set_weight(self, text: str) -> None:
        self.display.set_text(text)

    def weight_text(self) -> str:
        return self.display.text()

    def set_clock(self, text: str) -> None:
        self.time_display.set_text(text)

    def set_mode(self, text: str) -> None:
        self.mode_text = text or "CI-200"
        self.mode_label.setText(self.mode_text)

    def set_connected(self, connected: bool) -> None:
        self.connected = bool(connected)
        if not connected:
            self.set_state("OFF")

    def set_state(self, key: str) -> None:
        key = key if key in ("ST", "US", "OL") else "OFF"
        if not self.connected:
            key = "OFF"
        self.state_key = key
        self.state_label.setText(self.STATE_TEXT.get(key, "대기"))
        color = self.STATE_COLORS.get(key, self.STATE_COLORS["OFF"])
        self.status_bar.setStyleSheet(f"background:{color}; border:1px solid {color};")

    def show_no_frame(self) -> None:
        self.set_weight("0")
        self.set_state("OFF")


# --------------------------------------------------------------------------- #
# 통신 / 시뮬레이터 조작부 (통신 설정 대화상자 안에 들어간다)
# --------------------------------------------------------------------------- #
class CommBar(QFrame):
    """통신 설정 대화상자용 — COM 포트 · 속도 · [연결] · [시뮬레이터].

    시뮬레이터가 켜지면 아래 조작 줄(목표중량 · 차량 진입 · 영점 · OL · US)이 보인다.
    """

    def __init__(self, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.setObjectName("commBar")
        self._build_ui()

    def _build_ui(self) -> None:
        root = QVBoxLayout(self)
        root.setContentsMargins(8, 8, 8, 8)
        root.setSpacing(6)

        conn = QHBoxLayout()
        conn.setContentsMargins(0, 0, 0, 0)
        conn.setSpacing(6)

        lbl = QLabel("COM 포트")
        lbl.setStyleSheet("font-weight:700;")
        conn.addWidget(lbl)

        self.port_combo = QComboBox()
        self.port_combo.setEditable(True)
        self.port_combo.setMinimumWidth(96)
        conn.addWidget(self.port_combo)

        self.refresh_ports_btn = QPushButton("새로고침")
        self.refresh_ports_btn.setToolTip("시리얼 포트 목록 다시 읽기")
        conn.addWidget(self.refresh_ports_btn)

        conn.addWidget(QLabel("속도"))
        self.baud_combo = QComboBox()
        for code in sorted(BAUDRATE_TABLE):
            b = BAUDRATE_TABLE[code]
            self.baud_combo.addItem(f"{b}", b)
        self.baud_combo.setCurrentText("9600")
        conn.addWidget(self.baud_combo)

        self.connect_btn = QPushButton("연결")
        self.connect_btn.setCheckable(True)
        self.connect_btn.setMinimumWidth(72)
        self.connect_btn.setToolTip("CI-200 시리얼 포트 연결/해제")
        conn.addWidget(self.connect_btn)

        self.sim_btn = QPushButton("시뮬레이터")
        self.sim_btn.setCheckable(True)
        self.sim_btn.setMinimumWidth(84)
        self.sim_btn.setToolTip("실제 저울 없이 시뮬레이터로 시험")
        conn.addWidget(self.sim_btn)

        conn.addStretch(1)

        self.conn_status = QLabel("연결 안 됨")
        self.conn_status.setStyleSheet("color:#404040; font-weight:700;")
        conn.addWidget(self.conn_status)
        root.addLayout(conn)

        # ---- 시뮬레이터 조작 줄 (시뮬레이터 켜졌을 때만 표시) ------------
        self.sim_bar = QWidget()
        sim_row = QHBoxLayout(self.sim_bar)
        sim_row.setContentsMargins(0, 0, 0, 0)
        sim_row.setSpacing(6)
        sim_lbl = QLabel("목표 중량(kg)")
        sim_lbl.setStyleSheet("font-weight:700;")
        sim_row.addWidget(sim_lbl)

        self.sim_target_combo = QComboBox()
        self.sim_target_combo.setEditable(True)
        self.sim_target_combo.addItems(SIM_TARGETS)
        self.sim_target_combo.setCurrentText("15,000")
        self.sim_target_combo.setMinimumWidth(100)
        sim_row.addWidget(self.sim_target_combo)

        self.sim_enter_btn = QPushButton("차량 진입")
        self.sim_enter_btn.setToolTip("목표 중량까지 서서히 올라간 뒤 안정(ST) 상태가 됩니다")
        sim_row.addWidget(self.sim_enter_btn)

        self.sim_zero_btn = QPushButton("영점")
        sim_row.addWidget(self.sim_zero_btn)

        self.sim_overload_btn = QPushButton("OL")
        self.sim_overload_btn.setToolTip("과부하(OL) 상태를 흉내 냅니다")
        self.sim_overload_btn.setCheckable(True)
        sim_row.addWidget(self.sim_overload_btn)

        self.sim_unstable_btn = QPushButton("US")
        self.sim_unstable_btn.setToolTip("불안정(US) 상태를 흉내 냅니다")
        self.sim_unstable_btn.setCheckable(True)
        sim_row.addWidget(self.sim_unstable_btn)

        sim_row.addStretch(1)
        self.sim_bar.setVisible(False)
        self.sim_bar.setEnabled(False)
        root.addWidget(self.sim_bar)

    # ------------------------------------------------------------------ #
    def refresh_ports(self, preferred: Optional[str] = None) -> None:
        current = preferred or self.port_combo.currentText().strip()
        ports = list_serial_ports()
        self.port_combo.clear()
        self.port_combo.addItems(ports)
        if current:
            if current not in ports:
                self.port_combo.addItem(current)
            self.port_combo.setCurrentText(current)

    def set_connection_status(self, text: str, color: str = "#404040") -> None:
        self.conn_status.setText(text)
        self.conn_status.setStyleSheet(f"color:{color}; font-weight:700;")


__all__ = [
    "WeightBar", "LedWeightBar", "SevenSegment", "TruckIcon", "CommBar",
    "SIM_TARGETS", "format_led_weight",
]
