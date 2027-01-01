# -*- coding: utf-8 -*-
"""우상단 위젯들 — 현황 3단 박스 · 통신/상태 LED 램프 · 초대형 LED 중량판 · 통신/시뮬레이터 바."""

from __future__ import annotations

from decimal import Decimal
from typing import Dict, Optional

from PySide6.QtCore import Qt, QTimer
from PySide6.QtWidgets import (
    QComboBox, QFrame, QHBoxLayout, QLabel, QPushButton, QSizePolicy,
    QVBoxLayout, QWidget,
)

from ci200_protocol import BAUDRATE_TABLE, CI200Frame, list_serial_ports
from ui.style import BADGE_STYLES, BADGE_TEXT, ENTRY_STYLES

SIM_TARGETS = ["0", "1,000", "5,000", "10,000", "15,000", "20,000", "25,000", "40,000", "60,000"]


def format_led_weight(weight) -> str:
    """CI-200 중량을 LED 표시 문자열로: 정수면 정수(2,510), 아니면 소수 1자리(2,510.5)."""
    if weight is None:
        return "--"
    try:
        d = Decimal(str(weight))
    except Exception:
        return str(weight)
    if d == d.to_integral_value():
        return f"{d:,.0f}"
    return f"{d:,.1f}"


class WeightBanner(QFrame):
    """우상단 초대형 LED 중량판.

    왼쪽 2단 배지: 상 = 차량진입 / 차량대기, 하 = 중량안정 / 불안정 / 과부하.
    오른쪽 검정 LED 판: 밝은 초록 숫자 + 단위.
    """

    def __init__(self, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.setObjectName("weightBanner")
        self.setMinimumHeight(120)
        self.status_key = "OFF"
        self.entry_key = "OUT"
        self._build_ui()
        self.show_no_frame()

    def _build_ui(self) -> None:
        row = QHBoxLayout(self)
        row.setContentsMargins(8, 8, 8, 8)
        row.setSpacing(8)

        # ---- 왼쪽 2단 배지 ------------------------------------------------
        status_col = QVBoxLayout()
        status_col.setContentsMargins(0, 0, 0, 0)
        status_col.setSpacing(6)

        self.entry_label = QLabel("차량대기")
        self.entry_label.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.entry_label.setFixedSize(112, 50)
        status_col.addWidget(self.entry_label)

        self.state_label = QLabel("대기")
        self.state_label.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.state_label.setFixedSize(112, 50)
        status_col.addWidget(self.state_label)
        # 이전 코드/테스트 호환용 별칭
        self.badge = self.state_label

        row.addLayout(status_col)

        # ---- 검정 LED 판 ---------------------------------------------------
        led = QFrame()
        led.setObjectName("ledPanel")
        lh = QHBoxLayout(led)
        lh.setContentsMargins(0, 0, 0, 0)
        lh.setSpacing(0)

        self.weight_label = QLabel("0")
        self.weight_label.setObjectName("weightDisplay")
        self.weight_label.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.weight_label.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Expanding)
        self.weight_label.setMinimumHeight(98)
        lh.addWidget(self.weight_label, 1)

        self.unit_label = QLabel("kg")
        self.unit_label.setObjectName("weightUnit")
        self.unit_label.setAlignment(Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignVCenter)
        self.unit_label.setMinimumWidth(72)
        self.unit_label.setMinimumHeight(98)
        lh.addWidget(self.unit_label, 0)

        row.addWidget(led, 1)

    # ------------------------------------------------------------------ #
    def _set_state(self, key: str) -> None:
        self.status_key = key if key in ("ST", "US", "OL") else "OFF"
        self.state_label.setText(BADGE_TEXT.get(self.status_key, "대기"))
        base = BADGE_STYLES.get(self.status_key, BADGE_STYLES["OFF"])
        self.state_label.setStyleSheet(
            base + " border-radius:4px; font-size:13pt; font-weight:800;"
        )

    def _set_entry(self, key: str) -> None:
        self.entry_key = key if key in ("IN", "OUT") else "OUT"
        self.entry_label.setText("차량진입" if self.entry_key == "IN" else "차량대기")
        base = ENTRY_STYLES.get(self.entry_key, ENTRY_STYLES["OUT"])
        self.entry_label.setStyleSheet(
            base + " border-radius:4px; font-size:13pt; font-weight:800;"
        )

    def show_no_frame(self) -> None:
        """프레임이 없거나 연결이 끊겼을 때 빈 상태로 초기화."""
        self.weight_label.setText("0")
        self.unit_label.setText("kg")
        self._set_state("OFF")
        self._set_entry("OUT")

    def update_frame(self, frame: CI200Frame) -> None:
        """CI200Frame 한 개로 LED 판을 갱신."""
        if frame.status == "OL" or frame.weight is None:
            self.weight_label.setText("--")
        else:
            self.weight_label.setText(format_led_weight(frame.weight))
        self.unit_label.setText(frame.unit or "kg")
        self._set_state(frame.status)
        on_scale = frame.status == "OL" or (
            frame.weight is not None and float(frame.weight) > 0
        )
        self._set_entry("IN" if on_scale else "OUT")


class StatusColumn(QFrame):
    """우상단 현황 3단 박스: 체류차량 수 / 금일 계량수 / 금일 계량 총량."""

    def __init__(self, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.setObjectName("statusColumn")
        self.setFixedWidth(196)
        v = QVBoxLayout(self)
        v.setContentsMargins(6, 6, 6, 6)
        v.setSpacing(4)
        self.waiting_value = self._add_box(v, "체류차량 수", "0건", "statBoxLight", "statValueLight")
        self.done_value = self._add_box(v, "금일 계량수", "0건", "statBoxPink", "statValuePink")
        self.net_value = self._add_box(v, "금일 계량 총량", "0 kg", "statBoxAccent", "statValueAccent")

    @staticmethod
    def _add_box(parent_layout: QVBoxLayout, key: str, value: str,
                 box_name: str, value_name: str) -> QLabel:
        box = QFrame()
        box.setObjectName(box_name)
        h = QHBoxLayout(box)
        h.setContentsMargins(6, 4, 5, 4)
        h.setSpacing(4)
        k = QLabel(key)
        k.setObjectName("statKey")
        val = QLabel(value)
        val.setObjectName(value_name)
        val.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        h.addWidget(k, 1)
        h.addWidget(val, 0)
        parent_layout.addWidget(box)
        return val


class LampPanel(QFrame):
    """통신/상태 LED 램프 박스 — TX/RX 표시 + CI-200 연결·ST·US·OL 원형 램프."""

    LAMP_ORDER = ("conn", "ST", "US", "OL")
    LAMP_COLORS: Dict[str, str] = {
        "conn": "#2ecc71", "ST": "#2ecc71", "US": "#f5a623", "OL": "#ff4d4f",
    }
    LAMP_CAPTIONS = {"conn": "연결", "ST": "ST", "US": "US", "OL": "OL"}
    OFF_STYLE = "background:#1b2a40; border:2px solid #35507a; border-radius:13px;"

    def __init__(self, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.setObjectName("lampPanel")
        self.setMinimumWidth(246)
        self.tx_count = 0
        self.rx_count = 0
        self._dots: Dict[str, QLabel] = {}
        self._lamp_on: Dict[str, bool] = {k: False for k in self.LAMP_ORDER}
        self._build_ui()
        self.reset()
        self._idle = QTimer(self)
        self._idle.setSingleShot(True)
        self._idle.setInterval(600)
        self._idle.timeout.connect(lambda: self._set_link_active(False))

    def _build_ui(self) -> None:
        v = QVBoxLayout(self)
        v.setContentsMargins(8, 6, 8, 5)
        v.setSpacing(4)

        top = QHBoxLayout()
        top.setContentsMargins(0, 0, 0, 0)
        top.setSpacing(4)
        self.tx_tag = QLabel("TX")
        self.tx_tag.setObjectName("lampTag")
        self.tx_value = QLabel("0")
        self.tx_value.setObjectName("lampCount")
        self.rx_tag = QLabel("RX")
        self.rx_tag.setObjectName("lampTag")
        self.rx_value = QLabel("0")
        self.rx_value.setObjectName("lampCount")
        self.conn_text = QLabel("미연결")
        self.conn_text.setObjectName("lampState")
        self.conn_text.setProperty("state", "off")
        top.addWidget(self.tx_tag)
        top.addWidget(self.tx_value)
        top.addSpacing(8)
        top.addWidget(self.rx_tag)
        top.addWidget(self.rx_value)
        top.addStretch(1)
        top.addWidget(self.conn_text)
        v.addLayout(top)

        row = QHBoxLayout()
        row.setContentsMargins(2, 0, 2, 0)
        row.setSpacing(12)
        for key in self.LAMP_ORDER:
            col = QVBoxLayout()
            col.setContentsMargins(0, 0, 0, 0)
            col.setSpacing(1)
            dot = QLabel()
            dot.setFixedSize(26, 26)
            dot.setAlignment(Qt.AlignmentFlag.AlignCenter)
            dot.setStyleSheet(self.OFF_STYLE)
            cap = QLabel(self.LAMP_CAPTIONS[key])
            cap.setObjectName("lampCaption")
            cap.setAlignment(Qt.AlignmentFlag.AlignCenter)
            col.addWidget(dot, 0, Qt.AlignmentFlag.AlignHCenter)
            col.addWidget(cap)
            row.addLayout(col)
            self._dots[key] = dot
        row.addStretch(1)
        v.addLayout(row)

    # ------------------------------------------------------------------ #
    @staticmethod
    def _repolish(widget: QWidget) -> None:
        widget.style().unpolish(widget)
        widget.style().polish(widget)

    def _set_lamp(self, key: str, on: bool) -> None:
        on = bool(on)
        if self._lamp_on.get(key) == on:
            return
        self._lamp_on[key] = on
        dot = self._dots[key]
        if on:
            color = self.LAMP_COLORS[key]
            dot.setStyleSheet(
                f"background:{color}; border:2px solid #ffffff; border-radius:13px;"
            )
        else:
            dot.setStyleSheet(self.OFF_STYLE)

    def _set_link_active(self, active: bool) -> None:
        state = "true" if active else "false"
        for lb in (self.tx_value, self.rx_value):
            lb.setProperty("active", state)
            self._repolish(lb)

    def reset(self) -> None:
        """연결 끊김/시작 전 상태로 초기화."""
        self.tx_count = 0
        self.rx_count = 0
        self.tx_value.setText("0")
        self.rx_value.setText("0")
        self._set_link_active(False)
        for key in ("ST", "US", "OL"):
            self._set_lamp(key, False)
        self.set_connection(False)

    def reset_counts(self) -> None:
        self.tx_count = 0
        self.rx_count = 0
        self.tx_value.setText("0")
        self.rx_value.setText("0")

    def set_connection(self, connected: bool) -> None:
        self._set_lamp("conn", connected)
        self.conn_text.setText("연결됨" if connected else "미연결")
        self.conn_text.setProperty("state", "on" if connected else "off")
        self._repolish(self.conn_text)

    def update_frame(self, frame: CI200Frame) -> None:
        """프레임 상태(ST/US/OL)를 원형 LED 램프에 반영."""
        self._set_lamp("ST", frame.status == "ST")
        self._set_lamp("US", frame.status == "US")
        self._set_lamp("OL", frame.status == "OL")

    def show_no_frame(self) -> None:
        for key in ("ST", "US", "OL"):
            self._set_lamp(key, False)

    def pulse(self) -> None:
        """프레임 한 개 수신 — TX/RX 카운터를 올리고 송수신 표시를 깜빡인다."""
        self.tx_count += 1
        self.rx_count += 1
        self.tx_value.setText(f"{self.tx_count:,}")
        self.rx_value.setText(f"{self.rx_count:,}")
        self._set_link_active(True)
        self._idle.start()


class CommBar(QFrame):
    """헤더 바로 아래 얇은 통신/장비 바.

    첫 줄: COM 포트 · 속도 · [연결] · [시뮬레이터] · 연결 상태.
    둘째 줄(시뮬레이터가 켜졌을 때만 보임): 목표중량 · 차량 진입 · 영점 · OL · US.
    """

    def __init__(self, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.setObjectName("commBar")
        self._build_ui()

    def _build_ui(self) -> None:
        root = QVBoxLayout(self)
        root.setContentsMargins(10, 3, 10, 3)
        root.setSpacing(3)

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
        self.conn_status.setStyleSheet("color:#667085; font-weight:600;")
        conn.addWidget(self.conn_status)
        root.addLayout(conn)

        # ---- 시뮬레이터 조작 줄 (시뮬레이터 켜졌을 때만 표시) ------------
        self.sim_bar = QWidget()
        sim_row = QHBoxLayout(self.sim_bar)
        sim_row.setContentsMargins(0, 0, 0, 0)
        sim_row.setSpacing(6)
        sim_lbl = QLabel("목표 중량(kg)")
        sim_lbl.setStyleSheet("font-weight:700; color:#44506a;")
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

    def set_connection_status(self, text: str, color: str = "#667085") -> None:
        self.conn_status.setText(text)
        self.conn_status.setStyleSheet(f"color:{color}; font-weight:600;")


# 이전 이름 호환용
WeightPanel = WeightBanner


__all__ = [
    "WeightBanner", "StatusColumn", "LampPanel", "CommBar", "WeightPanel",
    "SIM_TARGETS", "format_led_weight",
]
