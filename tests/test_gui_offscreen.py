# -*- coding: utf-8 -*-
"""PySide6 GUI 헤드리스(offscreen) 테스트 — CAS 계량관리 v8.0 방식 UI.

실제 모니터 없이도 창을 만들고, 시뮬레이터 프레임을 받아
좌측 상단 「1차계량 완료(체류)」 목록 · 분홍색 필수 칸(차량번호·품명·거래처) ·
1차(F5)/2차(F6)/수동/계량(F8) 버튼과 단축키 · 우측 현황/LED · 계량완료내역 표,
A4 가로 3연식 계량증명서 양식, show_price(단가·금액 표시) 토글까지 확인한다.

    QT_QPA_PLATFORM=offscreen python3 -m pytest -q tests/test_gui_offscreen.py
"""

from __future__ import annotations

import os
import re
import sys
import time
from datetime import datetime, timedelta
from pathlib import Path

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

import pytest

ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

pytest.importorskip("PySide6")

from PySide6.QtCore import QDate, Qt  # noqa: E402
from PySide6.QtGui import QKeyEvent  # noqa: E402
from PySide6.QtCore import QEvent  # noqa: E402
from PySide6.QtTest import QTest  # noqa: E402
from PySide6.QtWidgets import QApplication, QDialog, QFrame, QLabel, QMessageBox  # noqa: E402

import exporter  # noqa: E402
from database import Database  # noqa: E402
from ui.main_window import (  # noqa: E402
    DONE_HEADERS, PRICE_HEADERS, WAITING_HEADERS, MainWindow, _EditDialog,
)

_APP = None


def _app() -> QApplication:
    global _APP
    if QApplication.instance() is None:
        _APP = QApplication(["ci200-test"])
    return QApplication.instance()


def pump(app: QApplication, cond=lambda: True, timeout: float = 6.0) -> bool:
    """이벤트 루프를 돌리며 조건이 참이 될 때까지 기다린다."""
    t0 = time.time()
    while time.time() - t0 < timeout:
        app.processEvents()
        if cond():
            return True
        time.sleep(0.005)
    app.processEvents()
    return cond()


class _MsgSpy:
    """모달 대화상자 대신 호출 내용을 기록하고 자동 응답한다."""

    def __init__(self):
        self.calls = []
        self.question_answer = QMessageBox.StandardButton.Yes
        self._orig = {}

    def install(self):
        spy = self

        def info(parent, title, text, *a, **k):
            spy.calls.append(("information", title, text))
            return QMessageBox.StandardButton.Ok

        def warn(parent, title, text, *a, **k):
            spy.calls.append(("warning", title, text))
            return QMessageBox.StandardButton.Ok

        def crit(parent, title, text, *a, **k):
            spy.calls.append(("critical", title, text))
            return QMessageBox.StandardButton.Ok

        def question(parent, title, text, *a, **k):
            spy.calls.append(("question", title, text))
            return spy.question_answer

        self._orig = {
            "information": QMessageBox.information,
            "warning": QMessageBox.warning,
            "critical": QMessageBox.critical,
            "question": QMessageBox.question,
        }
        QMessageBox.information = staticmethod(info)
        QMessageBox.warning = staticmethod(warn)
        QMessageBox.critical = staticmethod(crit)
        QMessageBox.question = staticmethod(question)

    def restore(self):
        for k, v in self._orig.items():
            setattr(QMessageBox, k, v)

    def last(self, kind=None):
        for c in reversed(self.calls):
            if kind is None or c[0] == kind:
                return c
        return None


@pytest.fixture()
def gui(tmp_path):
    app = _app()
    spy = _MsgSpy()
    spy.install()
    db = Database(str(tmp_path / "gui.db"))
    win = MainWindow(db)
    win.show()
    pump(app, timeout=0.2)
    yield app, win, db, spy
    try:
        win.shutdown()
    except Exception:
        pass
    win.close()
    app.processEvents()
    spy.restore()


def _stable_at(app, win, kg, timeout=4.0):
    """시뮬레이터 목표 중량을 kg 로 두고 ST 안정까지 기다린다."""
    win._sim.set_target(kg, duration=0.1)
    ok = pump(
        app,
        lambda: win._last_frame is not None
        and win._last_frame.status == "ST"
        and float(win._last_frame.weight) == float(kg),
        timeout=timeout,
    )
    assert ok, f"{kg} kg 안정 실패: {win._last_frame.summary() if win._last_frame else None}"
    pump(app, timeout=0.05)


def _xy(win, widget):
    p = widget.mapTo(win, widget.rect().topLeft())
    return p.x(), p.y()


# =========================================================================== #
# 1. v8.0 화면 배치 — 좌측 상단 체류 목록 · 분홍 필수 칸 · 5개 버튼 · 우측 LED/표
# =========================================================================== #
def test_mainwindow_layout_v8(gui):
    app, win, db, spy = gui

    # ---- 상단 메뉴·타이틀 배너 -------------------------------------------
    assert win.tab_bar.count() == 3
    assert [win.tab_bar.tabText(i) for i in range(3)] == ["차량계량", "보고서/검색", "환경설정"]
    assert win.stack.currentIndex() == 0
    assert win.title_label.text() == "전자저울 전북총판 차량계량 관리 시스템"
    assert "차량계량 관리 시스템" in win.windowTitle()

    # ---- 얇은 통신/장비 바: COM · 속도 · 연결 · 시뮬레이터 (조작 줄은 숨김) ----
    assert win.comm.port_combo.isVisible()
    assert win.comm.baud_combo.currentText() == "9600"
    assert win.comm.connect_btn.isCheckable() and win.comm.connect_btn.isVisible()
    assert win.comm.sim_btn.isCheckable() and win.comm.sim_btn.isVisible()
    assert win.comm.sim_bar.isVisible() is False

    # ---- 좌측 상단: 1차계량 완료(체류) 목록 --------------------------------
    assert WAITING_HEADERS == ["No", "차량번호", "품명", "거래처", "1차중량", "1차시각"]
    assert win.waiting_table.isVisible()
    assert win.waiting_table.columnCount() == len(WAITING_HEADERS)
    assert [win.waiting_table.horizontalHeaderItem(i).text() for i in range(6)] == WAITING_HEADERS
    assert win.waiting_table.rowCount() == 0
    assert win.waiting_count_badge.isVisible()
    assert win.waiting_count_badge.text() == "체류 0건"
    assert win.waiting_edit_btn.text() == "수정"
    assert win.waiting_delete_btn.text() == "삭제"
    assert win.waiting_refresh_btn.text() == "새로고침"
    labels = [lb.text() for lb in win.findChildren(QLabel)]
    assert "1차계량 완료 (체류)" in labels

    # ---- 좌측 「차량정보」 입력 폼 · 분홍색 필수 칸 ------------------------
    assert win.vehicle_panel.isVisible()
    assert any(lb.text() == "차량정보" for lb in win.findChildren(QLabel))
    assert win.mode_label.text() == "● 1차 대기"
    assert win.mode_label.property("mode") == "first"
    for e, name in (
        (win.vehicle_edit, "vehicleEdit"),
        (win.item_edit, "reqEdit"),
        (win.customer_edit, "reqEdit"),
    ):
        assert e.objectName() == name
        assert e.property("required") == "true"
        assert e.isReadOnly() is False and e.isVisible()
    from ui.style import STYLE
    assert "QLineEdit#reqEdit" in STYLE and "#ffe0e6" in STYLE
    assert "QLineEdit#vehicleEdit" in STYLE and "#ffe0e6" in STYLE
    req_labels = [lb for lb in win.findChildren(QLabel) if lb.objectName() == "reqLabel"]
    assert {lb.text() for lb in req_labels} == {"차량번호", "품명", "거래처"}

    for e in (win.driver_edit, win.note_edit, win.loss_pct_edit, win.date_edit):
        assert e.isVisible() and not e.isReadOnly()
    assert win.date_edit.date().toString("yyyy-MM-dd") == datetime.now().strftime("%Y-%m-%d")
    assert not hasattr(win, "site_edit")
    assert win.loss_pct_edit.text() == "0"
    assert win.loss_weight_label.text() == "0 kg"
    assert win.net_label.text() == "-- kg"
    # 차량번호 글씨가 다른 입력칸보다 크다
    assert win.vehicle_edit.font().pointSize() > win.customer_edit.font().pointSize()

    # 계량 표시 3칸(가로): 1차(공차)중량 / 2차(영차)중량 / 실중량 — 수동 ON 전에는 읽기전용
    assert win.first_weight_edit.isReadOnly() is True
    assert win.second_weight_edit.isReadOnly() is True
    assert win.first_time_edit.isReadOnly() is True
    assert win.second_time_edit.isReadOnly() is True
    assert win.first_time_edit.text() == "--:--:--" and win.second_time_edit.text() == "--:--:--"
    assert win.first_unit_label.text() == "kg" and win.second_unit_label.text() == "kg"
    assert "1차(공차)중량" in labels and "2차(영차)중량" in labels and "실중량" in labels
    x1 = _xy(win, win.first_weight_edit)[0]
    x2 = _xy(win, win.second_weight_edit)[0]
    x3 = _xy(win, win.net_label)[0]
    assert x1 < x2 < x3
    frames = {f.objectName() for f in win.vehicle_panel.findChildren(QFrame)}
    assert {"weightLight", "weightDark", "weightNet", "measureBox"} <= frames
    assert win.first_weight_edit.parent().objectName() == "weightLight"
    assert win.second_weight_edit.parent().objectName() == "weightDark"
    assert win.net_label.parent().objectName() == "weightNet"

    # ---- 동작 버튼: [1차(F5)] [2차(F6)] [수동] [계량(F8)] / [전표 출력] [PDF] [초기화]
    assert win.first_btn.text() == "1차(F5)"
    assert win.second_btn.text() == "2차(F6)"
    assert win.manual_btn.text() == "수동" and win.manual_btn.isCheckable()
    assert win.manual_btn.isChecked() is False
    assert win.measure_btn.text() == "계량(F8)"
    assert win.print_btn.text() == "전표 출력"
    assert win.pdf_btn.text() == "PDF"
    assert win.clear_btn.text() == "초기화"
    row1 = [win.first_btn, win.second_btn, win.manual_btn, win.measure_btn]
    row2 = [win.print_btn, win.pdf_btn, win.clear_btn]
    assert all(b.isVisible() for b in row1 + row2)
    ys1 = [_xy(win, b)[1] for b in row1]
    ys2 = [_xy(win, b)[1] for b in row2]
    xs1 = [_xy(win, b)[0] for b in row1]
    xs2 = [_xy(win, b)[0] for b in row2]
    assert max(ys1) - min(ys1) <= 2 and max(ys2) - min(ys2) <= 2
    assert max(ys1) < min(ys2)
    assert xs1 == sorted(xs1) and xs2 == sorted(xs2)

    # ---- 단축키: F5 / F6 / F8 이 실제 QShortcut 으로 등록돼 있다 ------------
    assert win.shortcut_first.key().toString() == "F5"
    assert win.shortcut_second.key().toString() == "F6"
    assert win.shortcut_measure.key().toString() == "F8"
    assert win.shortcut_print.key().toString() == "F3"
    assert all(sc.isEnabled() for sc in win._shortcuts)

    # ---- 우측 상단: 현황 3단 + 램프 + 초대형 LED 중량판 ---------------------
    assert win.status_col.isVisible()
    assert win.mini_waiting.text() == "0건"
    assert win.mini_done.text() == "0건"
    assert win.mini_net.text() == "0 kg"
    stat_labels = [lb.text() for lb in win.status_col.findChildren(QLabel)]
    assert "체류차량 수" in stat_labels
    assert "금일 계량수" in stat_labels
    assert "금일 계량 총량" in stat_labels
    assert win.lamps.isVisible()
    assert win.lamps.conn_text.text() == "미연결"
    assert set(win.lamps._dots.keys()) == {"conn", "ST", "US", "OL"}
    assert all(not v for v in win.lamps._lamp_on.values())
    assert win.lamps.tx_value.text() == "0" and win.lamps.rx_value.text() == "0"
    assert win.banner.isVisible()
    assert win.banner.weight_label.text() == "0"
    assert win.banner.unit_label.text() == "kg"
    assert win.banner.entry_label.text() == "차량대기"
    assert win.banner.state_label.text() == "대기"
    assert win.banner.badge is win.banner.state_label

    # ---- 배치 순서: 좌측 상단 체류 목록 → 그 아래 차량정보, 우측 상단 LED → 아래 완료 표
    wtx, wty = _xy(win, win.waiting_table)
    vtx, vty = _xy(win, win.vehicle_panel)
    dtx, dty = _xy(win, win.done_table)
    btx, bty = _xy(win, win.banner)
    assert wty < vty                          # 체류 목록이 차량정보 위
    assert wtx < dtx                          # 좌측 칼럼 / 우측 칼럼
    assert bty < dty                          # LED 판이 완료 표 위
    left_w = win.left_panel.width()
    right_w = win.right_panel.width()
    ratio = left_w / float(left_w + right_w)
    assert 0.33 <= ratio <= 0.43, ratio

    # ---- 우측 하단: 계량완료내역 ------------------------------------------
    assert DONE_HEADERS == [
        "No", "계량일자", "차량번호", "공차시간", "공차중량",
        "영차시간", "영차중량", "실중량", "거래처", "품목",
    ]
    assert win.done_table.columnCount() == len(DONE_HEADERS) == 10
    assert [win.done_table.horizontalHeaderItem(i).text() for i in range(10)] == DONE_HEADERS
    assert win.done_edit_btn.text() == "수정"
    assert win.done_reprint_btn.text() == "전표 재발행"
    assert win.done_delete_btn.text() == "삭제"
    assert win.done_search_btn.text() == "기간조회"
    assert win.done_excel_btn.text() == "엑셀"
    assert win.range_from.date() == QDate.currentDate()
    assert win.range_to.date() == QDate.currentDate()

    # ---- 맨 아래 상태바: 연결 배지 · 체류 건수 · 양식(기본 A4 3연식) · 시계 ---
    assert win.conn_badge.text() == "미연결"
    assert win.conn_badge.property("state") == "off"
    assert win.status_waiting.text() == "체류 데이터 0건"
    assert re.match(r"^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$", win.clock_label.text())
    assert win.clock_label.text()[:10] == datetime.now().strftime("%Y-%m-%d")
    assert win.print_format_combo.currentData() == "A4_3"
    assert win.print_format_combo.currentText() == "A4 3연식(가로)"
    assert win.db.get_setting("print_format") == "A4_3"

    # ---- 단가·금액은 기본 숨김(show_price=OFF) -----------------------------
    assert win.show_price is False
    assert win.price_panel.isVisible() is False
    assert win.unit_price_edit.isVisible() is False
    assert win.amount_label.isVisible() is False
    assert win.amount_label.text() == "0 원"
    assert win.report_table.columnCount() == 10
    assert "금액" not in win.summary_label.text()
    for h in WAITING_HEADERS + DONE_HEADERS:
        assert "금액" not in h and "단가" not in h

    # ---- 보고서/검색 표 · 환경설정 -----------------------------------------
    assert win.report_table.columnCount() == len(DONE_HEADERS)
    assert "검색 결과가 없습니다" in win.summary_label.text()
    assert win.set_company.text() == "전자저울 전북총판"
    assert win.set_bizno.text() == "604-09-45608"
    assert win.set_print_format.currentData() == "A4_3"
    assert win.set_show_price.isChecked() is False
    assert "단가·금액 표시" in win.set_show_price.text()
    assert win.set_auto_print.isChecked() is True
    assert win.auto_print is True


# =========================================================================== #
# 2. 단축키(F5/F6/F8) · 모드 표시 · 분홍 필수 칸 검증 · 시뮬레이터 LED/ST 가드
# =========================================================================== #
def test_shortcuts_modes_pink_validation_and_simulator(gui):
    app, win, db, spy = gui

    # ---- 수동 버튼 → 수동 입력 모드, 가중치 칸 편집 가능 ---------------------
    win.manual_btn.setChecked(True)
    pump(app, timeout=0.05)
    assert win.mode == "manual"
    assert win.mode_label.text() == "● 수동 입력"
    assert win.first_weight_edit.isReadOnly() is False
    assert win.second_weight_edit.isReadOnly() is False

    # ---- F5 키(QShortcut) → 1차 대기 모드 -----------------------------------
    QTest.keyClick(win, Qt.Key.Key_F5)
    pump(app, timeout=0.05)
    assert win.mode == "first" and win.mode_label.text() == "● 1차 대기"
    assert win.manual_btn.isChecked() is True     # 수동 토글은 유지

    # ---- 빈 분홍 필수 칸 → 경고 후 저장 안 함 --------------------------------
    win._clear_form(silent=True)
    win._set_mode("first")
    QTest.keyClick(win, Qt.Key.Key_F8)
    pump(app, timeout=0.05)
    assert spy.last("warning")[1] == "차량번호"
    assert db.count_waiting() == 0

    # 차량번호만 채우면 품명, 그다음 거래처를 묻는다
    win.vehicle_edit.setText("82가1234")
    win._on_measure()
    assert spy.last("warning")[1] == "품명"
    win.item_edit.setText("고철")
    win._on_measure()
    assert spy.last("warning")[1] == "거래처"
    win.customer_edit.setText("한국철강")

    # setChecked(True) 가 먼저였던 수동 모드를 끈다 → 다시 읽기전용 + 1차 대기
    win.manual_btn.setChecked(False)
    pump(app, timeout=0.05)
    assert win.mode == "first" and win.mode_label.text() == "● 1차 대기"
    assert win.first_weight_edit.isReadOnly() is True
    assert win.second_weight_edit.isReadOnly() is True
    assert win.first_weight_edit.property("manual") == "false"

    # 저울 중량이 없으면 경고 "중량 없음"
    n_before = len(spy.calls)
    win._on_measure()
    assert len(spy.calls) == n_before + 1
    assert spy.last("warning")[1] == "중량 없음"
    assert db.count_waiting() == 0

    # F6: 체류차량이 없으면 안내 "2차 계량"
    QTest.keyClick(win, Qt.Key.Key_F6)
    pump(app, timeout=0.05)
    assert win.mode == "second"
    assert spy.last("information")[1] == "2차 계량"
    assert db.count_waiting() == 0

    # ---- 시뮬레이터: LED 판·램프·배지 ---------------------------------------
    QTest.keyClick(win, Qt.Key.Key_F5)
    pump(app, timeout=0.05)
    assert win.mode == "first"
    # F5 가 폼을 비우므로 분홍 필수 칸을 다시 채워 둔다
    win.vehicle_edit.setText("82가1234")
    win.item_edit.setText("고철")
    win.customer_edit.setText("한국철강")
    win.comm.sim_btn.setChecked(True)
    assert win._sim is not None
    assert win.comm.sim_bar.isVisible() is True
    assert pump(app, lambda: win._last_frame is not None), "시뮬레이터 프레임이 도착하지 않음"
    assert pump(app, lambda: win.conn_badge.text() == "정상", timeout=2.0)
    assert win.conn_badge.property("state") == "on"
    assert win.lamps.conn_text.text() == "연결됨"
    assert win.lamps._lamp_on["conn"] is True
    assert win.lamps._lamp_on["ST"] is True
    assert win.lamps.rx_count > 0 and win.lamps.tx_count > 0
    assert win.banner.weight_label.text() == "0"
    assert win.banner.state_label.text() == "중량안정"
    assert win.banner.entry_label.text() == "차량대기"

    # 과부하(OL) -> LED 과부하, OL 램프, 계량 거부
    win.comm.sim_overload_btn.setChecked(True)
    assert pump(app, lambda: win._last_frame.status == "OL", timeout=3.0)
    assert win.banner.state_label.text() == "과부하"
    assert win.banner.entry_label.text() == "차량진입"
    assert win.banner.weight_label.text() == "--"
    assert win.lamps._lamp_on["OL"] is True and win.lamps._lamp_on["ST"] is False
    win._on_measure()
    assert spy.last("warning")[1] == "과부하 (OL)"
    assert db.count_waiting() == 0

    # 불안정(US) -> US 램프, 계량 거부
    win.comm.sim_unstable_btn.setChecked(True)
    assert win.comm.sim_overload_btn.isChecked() is False
    assert pump(app, lambda: win._last_frame.status == "US", timeout=3.0)
    assert win.banner.state_label.text() == "불안정"
    assert win.lamps._lamp_on["US"] is True and win.lamps._lamp_on["OL"] is False
    win._on_measure()
    assert spy.last("warning")[1] == "중량 불안정 (US)"
    assert db.count_waiting() == 0

    # 영점 -> ST 0
    win._on_sim_zero()
    assert pump(
        app,
        lambda: win._last_frame.status == "ST" and float(win._last_frame.weight) == 0.0,
        timeout=3.0,
    )
    assert win.banner.weight_label.text() == "0"
    assert win.banner.entry_label.text() == "차량대기"

    # 15,000 kg 진입 -> LED "15,000", 차량진입, 1차/2차 칸 실시간 연동
    win.comm.sim_target_combo.setCurrentText("15,000")
    win._sim.truck_duration = 0.15
    win.comm.sim_enter_btn.click()
    assert pump(
        app,
        lambda: win._last_frame.status == "ST" and float(win._last_frame.weight) == 15000.0,
        timeout=4.0,
    ), "15,000 kg 안정 실패"
    pump(app, timeout=0.1)
    assert win.banner.weight_label.text() == "15,000"
    assert win.banner.entry_label.text() == "차량진입"
    assert win.first_weight_edit.text() == "15,000"
    assert re.match(r"^\d{2}:\d{2}:\d{2}$", win.first_time_edit.text())
    assert win.second_weight_edit.text() == "15,000"

    # 시뮬레이터 끄면 조작 줄 숨김 + LED 판/램프/배지 초기화
    win.comm.sim_btn.setChecked(False)
    pump(app, timeout=0.1)
    assert win._sim is None
    assert win.comm.sim_bar.isVisible() is False
    assert win.banner.weight_label.text() == "0"
    assert win.conn_badge.text() == "미연결"
    assert win.first_weight_edit.text() == "--"


# =========================================================================== #
# 3. v8.0 전체 흐름: 1차(F5) → 입력 → 계량(F8) → 체류 클릭 → 2차(F6) → 계량(F8)
#    → 완료 + 계량증명서 자동 출력 (A4 3연식)
# =========================================================================== #
def test_full_flow_first_second_with_loss_and_auto_print(gui, monkeypatch):
    app, win, db, spy = gui
    printed = []

    def fake_print(html, fmt="A4_3", parent=None):
        printed.append((fmt, html))
        return True

    monkeypatch.setattr(exporter, "print_html_silent", fake_print)

    win.comm.sim_btn.setChecked(True)
    assert pump(app, lambda: win._last_frame is not None)
    _stable_at(app, win, 15000)

    # ---- 1차(F5): 폼을 비우고 1차 대기 --------------------------------------
    win.vehicle_edit.setText("이전차량")
    QTest.keyClick(win, Qt.Key.Key_F5)
    pump(app, timeout=0.05)
    assert win.mode == "first" and win.vehicle_edit.text() == ""

    # ---- 분홍 필수 칸 입력 후 계량(F8) --------------------------------------
    win.vehicle_edit.setText("82가1234")
    win.item_edit.setText("고철")
    win.customer_edit.setText("한국철강")
    win.driver_edit.setText("김기사")
    win.note_edit.setText("1번 창고")
    win.measure_btn.click()
    pump(app, timeout=0.1)

    assert db.count_waiting() == 1
    rec = db.get_waiting()[0]
    assert rec["vehicle_no"] == "82가1234" and rec["item"] == "고철" and rec["customer"] == "한국철강"
    assert rec["driver"] == "김기사" and rec["note"] == "1번 창고"
    assert rec["first_weight"] == 15000.0 and rec["status"] == "WAITING"
    assert printed == []                       # 1차 저장 때는 출력 없음

    # 좌측 상단 체류 목록 6칸 + 배지 + 현황
    assert win.waiting_table.rowCount() == 1
    assert win.waiting_table.item(0, 0).text() == "1"
    assert win.waiting_table.item(0, 1).text() == "82가1234"
    assert win.waiting_table.item(0, 2).text() == "고철"
    assert win.waiting_table.item(0, 3).text() == "한국철강"
    assert win.waiting_table.item(0, 4).text() == "15,000"
    assert re.match(r"^\d{2}:\d{2}:\d{2}$", win.waiting_table.item(0, 5).text())
    assert win.waiting_count_badge.text() == "체류 1건"
    assert win.mini_waiting.text() == "1건"
    assert win.status_waiting.text() == "체류 데이터 1건"
    assert win.mode == "second" and win.mode_label.text() == "● 2차 대기"
    assert "2차 계량 대상" in win.sel_label.text()

    # ---- 체류 목록에서 차량 클릭 → 폼 채움 + 2차 대기 ------------------------
    win._clear_form(silent=True)
    win._set_mode("first")
    win.waiting_table.selectRow(0)
    win._on_waiting_clicked(0, 0)
    pump(app, timeout=0.05)
    assert win.mode == "second"
    assert win.vehicle_edit.text() == "82가1234"
    assert win.item_edit.text() == "고철" and win.customer_edit.text() == "한국철강"
    assert win.first_weight_edit.text() == "15,000"
    assert win._find_target_waiting()["id"] == rec["id"]

    # ---- 출차 중량 5,000 kg (ST) → 2차 칸·실중량 미리보기 ---------------------
    _stable_at(app, win, 5000)
    assert win.second_weight_edit.text() == "5,000"
    assert win.net_label.text() == "10,000 kg"
    assert win.loss_weight_label.text() == "0 kg"

    # 감량 10% -> 감량중량 1,000 kg, 실중량 9,000 kg
    win.loss_pct_edit.setText("10")
    pump(app, timeout=0.05)
    assert win.loss_weight_label.text() == "1,000 kg"
    assert win.net_label.text() == "9,000 kg"

    # ---- 2차(F6) → 계량(F8): 확인 대화상자 없이 완료 + 자동 출력 -------------
    QTest.keyClick(win, Qt.Key.Key_F6)
    pump(app, timeout=0.05)
    assert win.mode == "second"
    n_before = len(spy.calls)
    QTest.keyClick(win, Qt.Key.Key_F8)
    pump(app, timeout=0.1)
    assert len(spy.calls) == n_before, "완료 과정에서 모달 대화상자가 떴다"

    done = db.search_done()
    assert len(done) == 1
    done = done[0]
    assert done["id"] == rec["id"] and done["status"] == "DONE"
    assert done["second_weight"] == 5000.0
    assert done["loss_pct"] == 10.0 and done["loss_weight"] == 1000.0
    assert done["net_weight"] == 9000.0 and done["amount"] == 0 and done["single_shot"] == 0
    assert done["note"] == "1번 창고"
    assert db.count_waiting() == 0

    # 화면 갱신: 체류 0건, 완료 내역 1건(10칸), 현황 3단
    assert win.waiting_table.rowCount() == 0
    assert win.waiting_count_badge.text() == "체류 0건"
    assert win.done_table.rowCount() == 1
    row = [win.done_table.item(0, c).text() for c in range(len(DONE_HEADERS))]
    assert row[0] == "1"
    assert row[1] == datetime.now().strftime("%Y-%m-%d")
    assert row[2] == "82가1234"
    assert re.match(r"^\d{2}:\d{2}:\d{2}$", row[3])
    assert row[4] == "15,000"
    assert re.match(r"^\d{2}:\d{2}:\d{2}$", row[5])
    assert row[6] == "5,000"
    assert row[7] == "9,000"
    assert row[8] == "한국철강" and row[9] == "고철"
    assert win.mini_waiting.text() == "0건"
    assert win.mini_done.text() == "1건"
    assert win.mini_net.text() == "9,000 kg"
    assert win.status_waiting.text() == "체류 데이터 0건"
    assert "완료 기록" in win.sel_label.text() and "금액" not in win.sel_label.text()
    assert win.first_weight_edit.text() == "15,000"
    assert win.second_weight_edit.text() == "5,000"
    assert win.net_label.text() == "9,000 kg"
    assert win.mode == "first"                  # 비수동 모드는 완료 후 1차 대기로

    # 자동 출력 1회 — 기본 양식 A4 3연식(가로) 계량증명서
    assert len(printed) == 1
    fmt, html = printed[0]
    assert fmt == "A4_3"
    assert "[공급자]" in html and "[  보관용  ]" in html and "[공급받는자]" in html
    assert "82가1234" in html and "9,000 kg" in html
    assert "금액" not in html and "단가" not in html
    assert "자동 출력" in win.statusBar().currentMessage()

    # 보고서/검색 탭에도 바로 반영된다 (오늘 범위)
    win.date_from.setDate(win.date_to.date().addDays(-7))
    win._on_report_search(silent=True)
    assert win.report_table.rowCount() == 1
    assert "완료 1건" in win.summary_label.text()
    assert "실중량 합계 9,000 kg" in win.summary_label.text()
    assert "금액" not in win.summary_label.text()

    # ---- 같은 차량으로 1차를 또 누르면 "2차로 전환할까요?" --------------------
    rid2 = db.save_first_weighing("11가1111", 5000, customer="군산골재", item="모래", unit="kg")
    win.loss_pct_edit.setText("0")
    win.vehicle_edit.setText("11가1111")
    win.customer_edit.setText("군산골재")
    win.item_edit.setText("모래")
    _stable_at(app, win, 2000)
    assert win.mode == "first"
    win._on_measure()
    assert spy.last("question")[1] == "미출차 기록 있음"
    assert win.mode == "second" and win._selected_waiting_id == rid2
    assert db.get(rid2)["status"] == "WAITING"     # 자동 완료되지 않는다
    assert win.done_table.rowCount() == 1
    # 이어서 2차 계량(F8)을 누르면 3,000 kg 으로 완료된다
    QTest.keyClick(win, Qt.Key.Key_F8)
    pump(app, timeout=0.1)
    rec2 = db.get(rid2)
    assert rec2["status"] == "DONE" and rec2["net_weight"] == 3000.0
    assert win.done_table.rowCount() == 2
    assert win.mini_done.text() == "2건"
    assert len(printed) == 2


# =========================================================================== #
# 4. 체류 없는 2차 안내 · 체류/완료 표 클릭 · 수정/삭제 · F3/F5/F6/F8 단축키
# =========================================================================== #
def test_waiting_done_rows_edit_delete_and_function_keys(gui, monkeypatch):
    app, win, db, spy = gui
    previews = []
    monkeypatch.setattr(
        exporter, "print_preview",
        lambda html, fmt="A4_3", parent=None: previews.append((fmt, html)),
    )
    now = datetime.now().replace(microsecond=0)
    r1 = db.save_first_weighing(
        "11가1111", 30000, customer="전주철강", item="고철", driver="이기사",
        site="익산", unit="kg", when=now - timedelta(minutes=55),
    )
    db.complete_second_weighing(r1, 5200, when=now - timedelta(minutes=40))
    r2 = db.save_first_weighing(
        "64바5555", 12400, customer="익산산업", item="알루미늄", driver="최기사",
        unit="kg", when=now - timedelta(minutes=35),
    )
    db.complete_second_weighing(r2, 3900, loss_pct=5, when=now - timedelta(minutes=20))
    w1 = db.save_first_weighing(
        "82가1234", 25000, customer="한국철강", item="고철", driver="김기사",
        unit="kg", when=now - timedelta(minutes=15),
    )
    db.save_first_weighing(
        "77다3333", 18500, customer="군산골재", item="모래", driver="박기사",
        unit="kg", when=now - timedelta(minutes=5),
    )
    win.refresh_waiting()
    win.refresh_done()
    win._on_report_search(silent=True)
    pump(app, timeout=0.1)

    # 체류 목록: 최신 1차가 위 (No 1 = 77다3333), 6칸
    assert win.waiting_table.rowCount() == 2
    assert [win.waiting_table.item(0, c).text() for c in range(5)] == [
        "1", "77다3333", "모래", "군산골재", "18,500",
    ]
    assert [win.waiting_table.item(1, c).text() for c in range(5)] == [
        "2", "82가1234", "고철", "한국철강", "25,000",
    ]
    assert re.match(r"^\d{2}:\d{2}:\d{2}$", win.waiting_table.item(1, 5).text())
    assert win.waiting_count_badge.text() == "체류 2건"
    assert win.mini_waiting.text() == "2건"
    assert win.mini_done.text() == "2건"
    assert win.status_waiting.text() == "체류 데이터 2건"
    # 금일 실중량 = 24,800 + 8,500*0.95=8,075 → 32,875
    assert win.mini_net.text() == "32,875 kg"

    # 계량완료내역: 최신 완료가 위, 감량 5% 반영된 실중량, 10칸
    assert win.done_table.rowCount() == 2
    assert win.done_table.item(0, 2).text() == "64바5555"
    assert win.done_table.item(0, 4).text() == "12,400"
    assert win.done_table.item(0, 6).text() == "3,900"
    assert win.done_table.item(0, 7).text() == "8,075"
    assert win.done_table.item(0, 8).text() == "익산산업"
    assert win.done_table.item(0, 9).text() == "알루미늄"
    assert win.done_table.item(1, 2).text() == "11가1111"
    assert win.done_table.item(1, 7).text() == "24,800"

    # 체류 행 클릭 -> 폼 자동 로드 + 2차 대기 모드 + 2차 대상 선택
    win._on_waiting_clicked(1, 0)
    pump(app, timeout=0.05)
    assert win.vehicle_edit.text() == "82가1234"
    assert win.customer_edit.text() == "한국철강"
    assert win.item_edit.text() == "고철"
    assert win.first_weight_edit.text() == "25,000"
    assert win.mode == "second" and win.mode_label.text() == "● 2차 대기"
    assert win._find_target_waiting()["id"] == w1
    assert "2차 계량 대상" in win.sel_label.text()

    # 완료 행 클릭 -> 확정값이 폼에 표시
    win.done_table.selectRow(0)
    win._on_done_clicked(0, 0)
    assert win._current_record["id"] == r2
    assert win._selected_waiting_id is None
    assert win.first_weight_edit.text() == "12,400"
    assert win.second_weight_edit.text() == "3,900"
    assert win.loss_pct_edit.text() == "5"
    assert win.net_label.text() == "8,075 kg"
    assert "완료 기록" in win.sel_label.text()

    # 차량정보 수정 (대화상자 없이 같은 반영 경로를 검증)
    updated = win._apply_edit_done(r2, {
        "vehicle_no": "64바5555", "customer": "익산산업", "item": "알루미늄",
        "driver": "최기사", "site": "김제", "note": "수정함",
        "loss_pct": 10.0, "first_weight": 12400.0, "second_weight": 3900.0,
    })
    assert updated["site"] == "김제" and updated["note"] == "수정함"
    assert updated["loss_pct"] == 10.0 and updated["loss_weight"] == 850.0
    assert updated["net_weight"] == 7650.0
    assert win.done_table.item(0, 7).text() == "7,650"
    assert win.note_edit.text() == "수정함"

    # 대화상자 위젯 자체도 값 검증을 한다
    rec_r2 = db.get(r2)
    dlg = _EditDialog(rec_r2, win)
    assert dlg.values()["loss_pct"] == 10.0
    assert "unit_price" not in dlg.values()        # show_price OFF -> 단가 칸 없음
    dlg.w1.setText("abc")
    assert dlg.values() is None
    # show_price ON 대화상자는 단가 칸을 포함한다
    dlg_price = _EditDialog(rec_r2, win, show_price=True)
    dlg_price.unit_price.setText("50")
    assert dlg_price.values()["unit_price"] == 50.0
    dlg_price.deleteLater()
    dlg.deleteLater()
    # 체류(WAITING) 기록 대화상자는 2차 중량을 바꾸지 않는다
    rec_w1 = db.get(w1)
    dlg_w = _EditDialog(rec_w1, win)
    vals_w = dlg_w.values()
    assert "second_weight" not in vals_w and vals_w["vehicle_no"] == "82가1234"
    dlg_w.deleteLater()

    # 삭제: 행 선택 후 [삭제] -> 확인 Yes -> 삭제
    win.done_table.selectRow(0)
    win._on_delete_done()
    assert db.get(r2) is None
    assert win.done_table.rowCount() == 1
    assert win.mini_done.text() == "1건"

    # 선택 없이 수정/삭제/전표 재발행을 누르면 안내만 하고 멈춘다
    win.done_table.clearSelection()
    win._on_edit_done()
    assert spy.last("information")[1] == "차량정보 수정"
    win._on_delete_done()
    assert spy.last("information")[1] == "삭제"
    win._on_reprint_done()
    assert spy.last("information")[1] == "전표 재발행"
    win.waiting_table.clearSelection()
    win._on_edit_waiting()
    assert spy.last("information")[1] == "차량정보 수정"

    # 새로고침 버튼
    win.waiting_refresh_btn.click()
    assert "새로고침" in win.statusBar().currentMessage()

    # F3: 선택 없음이면 안내 / 선택 기록이 있으면 미리보기(기본 A4 3연식)
    win._clear_form()
    win._on_report_search(silent=True)
    win.done_table.selectRow(0)
    win._on_done_clicked(0, 0)
    pump(app, timeout=0.05)
    QTest.keyClick(win, Qt.Key.Key_F3)
    pump(app, timeout=0.05)
    assert len(previews) == 1 and previews[0][0] == "A4_3"
    assert "[공급자]" in previews[0][1]

    # F8 키: 중량 없음 경고가 뜨는지 -> 키 이벤트가 _on_measure 로 연결
    QTest.keyClick(win, Qt.Key.Key_F5)
    pump(app, timeout=0.05)
    assert win.mode == "first" and win.vehicle_edit.text() == ""
    n_before = len(spy.calls)
    win.keyPressEvent(QKeyEvent(QEvent.Type.KeyPress, Qt.Key.Key_F8, Qt.KeyboardModifier.NoModifier))
    assert len(spy.calls) == n_before + 1 and spy.last("warning")[1] == "차량번호"
    # F3: 선택 없음이면 안내
    win._clear_form()
    win.keyPressEvent(QKeyEvent(QEvent.Type.KeyPress, Qt.Key.Key_F3, Qt.KeyboardModifier.NoModifier))
    assert spy.last("information")[1] == "전표 출력"


# =========================================================================== #
# 5. 수동(1회계량) · 1회 단발 · 수동 1차/2차 · 자동 출력 ON/OFF
# =========================================================================== #
def test_manual_mode_single_shot_and_manual_two_step(gui, monkeypatch):
    app, win, db, spy = gui
    printed = []

    def fake_print(html, fmt="A4_3", parent=None):
        printed.append(fmt)
        return True

    monkeypatch.setattr(exporter, "print_html_silent", fake_print)

    # ---- 수동 버튼 → 수동 입력 모드 ----------------------------------------
    win.manual_btn.setChecked(True)
    pump(app, timeout=0.05)
    assert win.manual_btn.isChecked() is True
    assert win.mode == "manual" and win.mode_label.text() == "● 수동 입력"
    assert win.mode_label.property("mode") == "manual"
    assert win.first_weight_edit.isReadOnly() is False
    assert win.second_weight_edit.isReadOnly() is False
    assert win.first_weight_edit.property("manual") == "true"

    # 분홍 필수 칸 검증 (수동 모드)
    win._clear_form(silent=True)
    assert win.mode == "manual"
    win.measure_btn.click()
    pump(app, timeout=0.05)
    assert spy.last("warning")[1] == "차량번호"

    # ---- 1회계량: 1차중량 12,000 / 2차중량 2,000 → 실중량 10,000 ------------
    win.vehicle_edit.setText("33가3333")
    win.item_edit.setText("고철")
    win.customer_edit.setText("전주철강")
    win.first_weight_edit.setText("12,000")
    win.second_weight_edit.setText("2,000")
    pump(app, timeout=0.05)
    assert win.net_label.text() == "10,000 kg"
    win.measure_btn.click()
    pump(app, timeout=0.1)

    rows = [r for r in db.search_done() if r["vehicle_no"] == "33가3333"]
    assert len(rows) == 1
    rec = rows[0]
    assert rec["status"] == "DONE" and rec["single_shot"] == 0
    assert rec["first_weight"] == 12000.0 and rec["second_weight"] == 2000.0
    assert rec["net_weight"] == 10000.0 and rec["amount"] == 0
    assert db.count_waiting() == 0
    assert win.done_table.rowCount() == 1
    assert win.done_table.item(0, 4).text() == "12,000"
    assert win.done_table.item(0, 6).text() == "2,000"
    assert win.done_table.item(0, 7).text() == "10,000"
    assert win.mode == "manual"                    # 수동 입력 모드 유지
    assert printed == ["A4_3"]
    assert "자동 출력" in win.statusBar().currentMessage()

    # ---- 1회 단발: 2차중량 비움 + 감량 5% → 8,000 → 7,600, single_shot=1 -----
    win.clear_btn.click()
    pump(app, timeout=0.05)
    win.vehicle_edit.setText("44라4444")
    win.item_edit.setText("모래")
    win.customer_edit.setText("군산골재")
    win.first_weight_edit.setText("8,000")
    win.second_weight_edit.setText("")
    win.loss_pct_edit.setText("5")
    pump(app, timeout=0.05)
    assert win.second_weight_edit.isReadOnly() is False
    assert win.loss_weight_label.text() == "400 kg"
    assert win.net_label.text() == "7,600 kg"
    win.measure_btn.click()
    pump(app, timeout=0.1)
    single = [r for r in db.search_done() if r["vehicle_no"] == "44라4444"][0]
    assert single["single_shot"] == 1 and single["first_weight"] == 8000.0
    assert single["second_weight"] == 0.0 and single["net_weight"] == 7600.0
    assert single["loss_weight"] == 400.0
    assert win.done_table.rowCount() == 2
    row0 = [win.done_table.item(0, c).text() for c in range(len(DONE_HEADERS))]
    assert row0[2] == "44라4444" and row0[4] == "8,000"
    assert row0[6] == "1회" and row0[7] == "7,600"
    assert win.second_weight_edit.text() == "1회"
    assert len(printed) == 2

    # 잘못된 수동 중량 -> 경고
    win.first_weight_edit.setText("abc")
    win.measure_btn.click()
    pump(app, timeout=0.05)
    assert spy.last("warning")[1] == "1차 중량"

    # ---- 수동 OFF -> 읽기전용 + 1차 대기 ------------------------------------
    win.manual_btn.setChecked(False)
    pump(app, timeout=0.05)
    assert win.mode == "first" and win.mode_label.text() == "● 1차 대기"
    assert win.first_weight_edit.isReadOnly() is True
    assert win.second_weight_edit.isReadOnly() is True
    assert win.first_weight_edit.property("manual") == "false"

    # ---- 수동 ON + 1차(F5) → 계량(F8) → 체류 등록, 2차도 수동 중량으로 완료 --
    win.manual_btn.setChecked(True)
    pump(app, timeout=0.05)
    QTest.keyClick(win, Qt.Key.Key_F5)
    pump(app, timeout=0.05)
    assert win.mode == "first"
    win.vehicle_edit.setText("55나2222")
    win.item_edit.setText("비철")
    win.customer_edit.setText("한국철강")
    win.first_weight_edit.setText("20,000")
    win.loss_pct_edit.setText("0")
    pump(app, timeout=0.05)
    win.measure_btn.click()
    pump(app, timeout=0.1)
    assert db.count_waiting() == 1
    assert win.mode == "second"
    win.second_weight_edit.setText("5,000")
    pump(app, timeout=0.05)
    assert win.net_label.text() == "15,000 kg"
    win.measure_btn.click()
    pump(app, timeout=0.1)
    rec2 = [r for r in db.search_done() if r["vehicle_no"] == "55나2222"][0]
    assert rec2["net_weight"] == 15000.0 and rec2["status"] == "DONE"
    assert win.mode == "manual"
    assert len(printed) == 3

    # ---- auto_print OFF -> 완료해도 자동 출력 안 함 --------------------------
    db.set_setting("auto_print", "0")
    win._apply_settings_flags()
    assert win.auto_print is False
    win.clear_btn.click()
    pump(app, timeout=0.05)
    win.vehicle_edit.setText("66다6666")
    win.item_edit.setText("모래")
    win.customer_edit.setText("군산골재")
    win.first_weight_edit.setText("5,000")
    win.second_weight_edit.setText("")
    win.loss_pct_edit.setText("0")
    pump(app, timeout=0.05)
    win.measure_btn.click()
    pump(app, timeout=0.1)
    assert len(printed) == 3
    assert "자동 출력" not in win.statusBar().currentMessage()
    assert db.search_done(vehicle_no="66다6666")


# =========================================================================== #
# 6. show_price 토글 — 화면·표·환경설정·계량증명서·엑셀에 단가·금액 숨김/표시
# =========================================================================== #
def test_show_price_toggle_hides_and_shows_price_ui(gui, tmp_path):
    app, win, db, spy = gui
    from openpyxl import load_workbook

    assert win.show_price is False
    assert win.price_panel.isVisible() is False

    # OFF 상태에서 저장한 기록(단가 100) — 화면·표에는 금액이 보이지 않는다
    rid = db.save_manual_weighing(
        "82가1234", 12000, 2000, customer="한국철강", item="고철", loss_pct=5,
        unit_price=100,
    )
    assert db.get(rid)["amount"] == 950000
    win.refresh_waiting()
    win.refresh_done()
    win._on_report_search(silent=True)
    pump(app, timeout=0.05)

    assert win.done_table.columnCount() == 10
    assert win.report_table.columnCount() == 10
    assert [win.done_table.horizontalHeaderItem(i).text() for i in range(10)] == DONE_HEADERS
    row_texts = [win.done_table.item(0, c).text() for c in range(10)]
    assert "950,000" not in row_texts and "100" not in row_texts
    assert "금액" not in win.summary_label.text()

    # ---- 환경설정에서 단가·금액 표시 ON -------------------------------------
    win.tab_bar.setCurrentIndex(2)
    pump(app, timeout=0.05)
    assert win.set_show_price.isVisible() and win.set_show_price.isChecked() is False
    win.set_show_price.setChecked(True)
    win._on_save_settings()
    pump(app, timeout=0.05)
    assert db.get_setting("show_price") == "1"
    assert win.show_price is True
    assert win.price_panel.isHidden() is False
    assert win.unit_price_edit.isHidden() is False
    assert win.amount_label.isHidden() is False

    # 표 열: 단가·금액 2열 추가 (12칸)
    assert win.done_table.columnCount() == 12
    assert win.report_table.columnCount() == 12
    assert [win.done_table.horizontalHeaderItem(i).text() for i in range(12)] == DONE_HEADERS + PRICE_HEADERS
    assert [win.report_table.horizontalHeaderItem(i).text() for i in range(12)] == DONE_HEADERS + PRICE_HEADERS
    assert PRICE_HEADERS == ["단가", "금액"]
    assert win.done_table.item(0, 10).text() == "100"
    assert win.done_table.item(0, 11).text() == "950,000"
    assert win.report_table.item(0, 10).text() == "100"
    assert win.report_table.item(0, 11).text() == "950,000"
    assert "금액 합계 950,000 원" in win.summary_label.text()

    # ---- 메인 폼: 단가 입력 → 금액 자동 계산 미리보기 ------------------------
    win.tab_bar.setCurrentIndex(0)
    pump(app, timeout=0.05)
    assert win.price_panel.isVisible() is True
    assert win.unit_price_edit.isVisible() is True
    assert win.amount_label.isVisible() is True
    win.manual_btn.setChecked(True)
    pump(app, timeout=0.05)
    win._clear_form(silent=True)
    win.vehicle_edit.setText("77다3333")
    win.item_edit.setText("고철")
    win.customer_edit.setText("익산산업")
    win.first_weight_edit.setText("12000")
    win.second_weight_edit.setText("2000")
    win.loss_pct_edit.setText("5")
    win.unit_price_edit.setText("100")
    pump(app, timeout=0.05)
    assert win.net_label.text() == "9,500 kg"
    assert win.amount_label.text() == "950,000 원"

    win.measure_btn.click()
    pump(app, timeout=0.1)
    rec = db.search_done(vehicle_no="77다3333")[0]
    assert rec["unit_price"] == 100.0 and rec["amount"] == 950000
    assert win.done_table.rowCount() == 2
    row0 = [win.done_table.item(0, c).text() for c in range(12)]
    assert row0[2] == "77다3333" and row0[10] == "100" and row0[11] == "950,000"

    # 계량증명서(3연식)·엑셀에도 단가·금액이 들어간다
    html, fmt = win._build_ticket(rec)
    assert fmt == "A4_3" and ">단 가<" in html and ">금 액<" in html
    assert ">950,000 원<" in html and ">100 원<" in html
    xlsx = tmp_path / "price_on.xlsx"
    exporter.export_excel(db.search_done(), str(xlsx), db.get_settings())
    ws = load_workbook(str(xlsx)).active
    assert ws.max_column == 14
    headers = [ws.cell(row=4, column=c).value for c in range(1, 15)]
    assert headers[10] == "단가" and headers[11] == "금액"

    # ---- 다시 OFF: 단가·금액 UI·열·문서에서 모두 사라진다 --------------------
    win.tab_bar.setCurrentIndex(2)
    pump(app, timeout=0.05)
    win.set_show_price.setChecked(False)
    win._on_save_settings()
    pump(app, timeout=0.05)
    assert db.get_setting("show_price") == "0" and win.show_price is False
    assert win.price_panel.isHidden() is True
    win.tab_bar.setCurrentIndex(0)
    pump(app, timeout=0.05)
    assert win.price_panel.isVisible() is False
    assert win.unit_price_edit.isVisible() is False
    assert win.amount_label.isVisible() is False
    assert win.done_table.columnCount() == 10
    assert win.report_table.columnCount() == 10
    assert [win.done_table.horizontalHeaderItem(i).text() for i in range(10)] == DONE_HEADERS
    assert "금액" not in win.summary_label.text()
    html_off, _ = win._build_ticket(rec)
    assert ">단 가<" not in html_off and "950,000" not in html_off


# =========================================================================== #
# 7. 보고서/검색 탭 · 인쇄 양식 전환 · PDF · 환경설정 저장 · 탭 복귀
# =========================================================================== #
def test_report_tab_print_formats_pdf_and_settings(gui, tmp_path, monkeypatch):
    app, win, db, spy = gui
    previews = []
    monkeypatch.setattr(
        exporter, "print_preview",
        lambda html, fmt="A4_3", parent=None: previews.append(fmt),
    )
    monkeypatch.setattr(
        exporter, "print_html_silent",
        lambda html, fmt="A4_3", parent=None: True,
    )
    now = datetime.now().replace(microsecond=0)
    r1 = db.save_first_weighing(
        "82가1234", 25000, customer="한국철강", item="고철", driver="김기사",
        unit="kg", when=now - timedelta(minutes=50),
    )
    db.complete_second_weighing(r1, 9500, loss_pct=10, when=now - timedelta(minutes=40))
    r2 = db.save_first_weighing(
        "55나2222", 12500, customer="군산골재", item="모래", driver="이기사",
        unit="kg", when=now - timedelta(minutes=30),
    )
    db.complete_second_weighing(r2, 2500, when=now - timedelta(minutes=20))
    win.refresh_waiting()
    win.refresh_done()
    win._on_report_search(silent=True)

    # ---- 보고서/검색 탭 전환 ------------------------------------------------
    win.tab_bar.setCurrentIndex(1)
    pump(app, timeout=0.1)
    assert win.stack.currentIndex() == 1
    win._set_default_report_range()
    win._on_report_search()
    assert win.report_table.rowCount() == 2
    assert "완료 2건" in win.summary_label.text()
    # 실중량 = |25000-9500|*0.9=13,950 + 10,000 = 23,950
    assert "실중량 합계 23,950 kg" in win.summary_label.text()
    assert "금액" not in win.summary_label.text()

    win.flt_vehicle.setText("82가")
    win._on_report_search()
    assert win.report_table.rowCount() == 1
    assert win.report_table.item(0, 2).text() == "82가1234"
    assert win.report_table.item(0, 4).text() == "25,000"
    assert win.report_table.item(0, 6).text() == "9,500"
    assert win.report_table.item(0, 7).text() == "13,950"
    win.flt_vehicle.setText("없는차량")
    win._on_report_search()
    assert win.report_table.rowCount() == 0
    assert "검색 결과가 없습니다" in win.summary_label.text()
    win.flt_vehicle.setText("")
    win.today_btn.click()
    assert win.report_table.rowCount() == 2
    win.month_btn.click()
    assert win.report_table.rowCount() == 2

    # 보고서 표 클릭 -> 폼 로드 + 현재 기록
    win.report_table.selectRow(1)
    win._on_report_clicked(1, 0)
    assert win._current_record is not None
    assert win.vehicle_edit.text() == "82가1234"

    # ---- 계량증명서 양식: 기본 A4 3연식(가로) -------------------------------
    win._current_record = db.get(r1)
    html, fmt = win._build_ticket(win._current_record)
    assert fmt == "A4_3"
    assert "[공급자]" in html and "[  보관용  ]" in html and "[공급받는자]" in html
    assert "82가1234" in html and "13,950 kg" in html and "10 %" in html and "1,550 kg" in html
    assert "금액" not in html and "단가" not in html

    # 80mm 영수증 양식
    win.print_format_combo.setCurrentIndex(1)
    pump(app, timeout=0.05)
    assert win.db.get_setting("print_format") == "80mm"
    html80, fmt80 = win._build_ticket(win._current_record)
    assert fmt80 == "80mm" and "size: 80mm auto" in html80 and "13,950.0 kg" in html80
    assert "금액" not in html80 and "단가" not in html80

    # A4 1매(세로) 양식
    win.print_format_combo.setCurrentIndex(2)
    pump(app, timeout=0.05)
    assert win.db.get_setting("print_format") == "A4"
    html_a4, fmt_a4 = win._build_ticket(win._current_record)
    assert fmt_a4 == "A4" and "size: A4 portrait" in html_a4
    assert "금액" not in html_a4 and "단가" not in html_a4

    # 다시 기본(A4 3연식)으로
    win.print_format_combo.setCurrentIndex(0)
    pump(app, timeout=0.05)
    assert win.db.get_setting("print_format") == "A4_3"

    # ---- PDF 3종 생성 --------------------------------------------------------
    from exporter import build_list_html, html_to_pdf
    html3, _ = win._build_ticket(win._current_record)
    win.print_format_combo.setCurrentIndex(1)
    pump(app, timeout=0.05)
    html80, _ = win._build_ticket(win._current_record)
    win.print_format_combo.setCurrentIndex(2)
    pump(app, timeout=0.05)
    htmla4, _ = win._build_ticket(win._current_record)
    win.print_format_combo.setCurrentIndex(0)
    pump(app, timeout=0.05)

    pdf3 = tmp_path / "slip_3part.pdf"
    pdf80 = tmp_path / "slip_80mm.pdf"
    pdfa4 = tmp_path / "slip_a4.pdf"
    html_to_pdf(html3, str(pdf3), "A4_3")
    html_to_pdf(html80, str(pdf80), "80mm")
    html_to_pdf(htmla4, str(pdfa4), "A4")
    for p in (pdf3, pdf80, pdfa4):
        assert p.exists() and p.stat().st_size > 800
        assert p.read_bytes()[:4] == b"%PDF"

    # 목록 HTML (보고서 검색 결과 2건, show_price OFF -> 10칸)
    html_list = build_list_html(win._search_results, db.get_settings())
    assert "금액" not in html_list and "단가" not in html_list
    assert html_list.count("<th>") == 10

    # F3 -> 기본 양식(A4 3연식) 미리보기
    win._current_record = db.get(r1)
    QTest.keyClick(win, Qt.Key.Key_F3)
    pump(app, timeout=0.05)
    assert previews == ["A4_3"]

    # ---- 엑셀 내보내기 (show_price OFF -> 12열) ------------------------------
    xlsx = tmp_path / "out.xlsx"
    exporter.export_excel(win._search_results, str(xlsx), db.get_settings())
    assert xlsx.exists() and xlsx.stat().st_size > 3000

    # ---- 환경설정 저장 + 타이틀 배너 회사명 반영 -------------------------------
    win.tab_bar.setCurrentIndex(2)
    pump(app, timeout=0.1)
    assert win.stack.currentIndex() == 2
    win.set_company.setText("전자저울 전북총판")
    win.set_phone.setText("063-717-5033")
    win.set_fax.setText("063-717-5034")
    win.set_prefix.setText("WB")
    win.set_ticket_note.setText("계량 후 이상이 있으면 즉시 연락 바랍니다.")
    win.set_auto_print.setChecked(False)
    win._on_save_settings()
    assert win.db.get_setting("weigh_prefix") == "WB"
    assert win.db.get_setting("phone") == "063-717-5033"
    assert win.db.get_setting("fax") == "063-717-5034"
    assert win.db.get_setting("auto_print") == "0"
    assert win.auto_print is False
    assert win.db.next_weigh_no().startswith("WB-")
    assert win.print_format_combo.currentData() == win.db.get_setting("print_format")
    assert win.title_label.text() == "전자저울 전북총판 차량계량 관리 시스템"

    win.set_company.setText("테스트상사")
    win._on_save_settings()
    assert win.title_label.text() == "테스트상사 차량계량 관리 시스템"
    win.set_company.setText("전자저울 전북총판")
    win._on_save_settings()
    assert win.title_label.text() == "전자저울 전북총판 차량계량 관리 시스템"

    # ---- 차량계량 탭으로 돌아오면 자동 새로고침 --------------------------------
    win.tab_bar.setCurrentIndex(0)
    pump(app, timeout=0.1)
    assert win.stack.currentIndex() == 0
    assert win.waiting_table.rowCount() == 0
    assert win.done_table.rowCount() == 2


if __name__ == "__main__":
    sys.exit(pytest.main([__file__, "-v"]))
