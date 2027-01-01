# -*- coding: utf-8 -*-
"""PySide6 GUI 헤드리스(offscreen) 테스트 — 무인 차량계량 관리 시스템 UI 배치(영상 frame_1 기준).

실제 모니터 없이도 창을 만들고, 시뮬레이터 프레임을 받아
메뉴/타이틀 배너/통신 바/좌측 「차량정보」(3단 계량 박스·2줄 버튼)/
우측 현황 3단·LED 램프·초대형 LED 중량판/체류차량·계량완료내역 표/맨 아래 상태바까지
확인한 뒤 1차 저장 -> 2차 완료(감량) -> 보고서/검색/엑셀/계량표/PDF/설정을 눌러 본다.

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

from PySide6.QtCore import Qt  # noqa: E402
from PySide6.QtGui import QKeyEvent  # noqa: E402
from PySide6.QtCore import QEvent  # noqa: E402
from PySide6.QtWidgets import QApplication, QLabel, QMessageBox  # noqa: E402

from database import Database  # noqa: E402
from ui.main_window import (  # noqa: E402
    DONE_HEADERS, WAITING_HEADERS, MainWindow,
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


# =========================================================================== #
# 1. 영상 UI 배치 (메뉴·타이틀 · 통신 바 · 좌 차량정보 · 우 현황/LED/표 · 상태바)
# =========================================================================== #
def test_mainwindow_layout_matches_field_ui(gui):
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

    # ---- 카메라 영역 없음 ---------------------------------------------------
    for attr in (
        "cam1_pane", "cam2_pane", "cam1_title", "cam2_title",
        "cam1_placeholder", "cam2_placeholder", "_build_camera_pane",
    ):
        assert not hasattr(win, attr), attr
    assert all("카메라" not in lb.text() for lb in win.findChildren(QLabel))
    from ui.style import STYLE
    assert "camera" not in STYLE.lower()

    # ---- 좌측 「차량정보」 패널 -------------------------------------------
    assert win.vehicle_panel.isVisible()
    assert any(lb.text() == "차량정보" for lb in win.findChildren(QLabel))
    assert win.manual_btn.text() == "수기 계량" and win.manual_btn.isCheckable()
    assert win.manual_btn.isVisible()
    for e in (win.vehicle_edit, win.customer_edit, win.item_edit,
              win.driver_edit, win.note_edit, win.loss_pct_edit):
        assert e.isVisible() and e.isReadOnly() is False
    assert win.date_edit.date().toString("yyyy-MM-dd") == datetime.now().strftime("%Y-%m-%d")
    assert not hasattr(win, "site_edit")
    assert win.first_weight_edit.isReadOnly() is True
    assert win.second_weight_edit.isReadOnly() is True
    assert win.first_time_edit.isReadOnly() is True
    assert win.second_time_edit.isReadOnly() is True
    assert win.first_time_edit.text() == "--:--:--"
    assert win.second_time_edit.text() == "--:--:--"
    assert win.first_unit_label.text() == "kg" and win.second_unit_label.text() == "kg"
    assert win.loss_pct_edit.text() == "0"
    assert win.loss_weight_label.text() == "0 kg"
    assert win.net_label.text() == "-- kg"
    # 차량번호 글씨가 다른 입력칸보다 크다
    assert win.vehicle_edit.font().pointSize() > win.customer_edit.font().pointSize()

    # 계량 표시 3단 박스: 1차(공차)계량 → 2차(영차)계량 → 실중량(강조)
    labels = [lb.text() for lb in win.findChildren(QLabel)]
    assert "1차(공차)계량" in labels and "2차(영차)계량" in labels and "실중량" in labels
    y1 = win.first_weight_edit.mapTo(win, win.first_weight_edit.rect().topLeft()).y()
    y2 = win.second_weight_edit.mapTo(win, win.second_weight_edit.rect().topLeft()).y()
    y3 = win.net_label.mapTo(win, win.net_label.rect().topLeft()).y()
    assert y1 < y2 < y3
    # 1차는 밝은 박스, 2차는 짙은 슬레이트 박스, 실중량은 강조 박스
    from PySide6.QtWidgets import QFrame
    frames = {f.objectName(): f for f in win.vehicle_panel.findChildren(QFrame)}
    assert "weightLight" in frames and "weightDark" in frames
    assert win.net_label.objectName() == "netBox"
    assert win.first_weight_edit.parent().objectName() == "weightLight"
    assert win.second_weight_edit.parent().objectName() == "weightDark"

    # 버튼 2줄
    assert win.first_btn.text() == "1차 저장 (F1)"
    assert win.second_btn.text() == "2차 완료 (F2)"
    assert win.single_btn.text() == "1회"
    assert win.print_btn.text() == "전표 출력 (F3)"
    assert win.pdf_btn.text() == "PDF"
    assert win.clear_btn.text() == "초기화"
    row1 = [win.first_btn, win.second_btn, win.single_btn]
    row2 = [win.print_btn, win.pdf_btn, win.clear_btn]
    assert all(b.isVisible() for b in row1 + row2)
    ys1 = [b.mapTo(win, b.rect().topLeft()).y() for b in row1]
    ys2 = [b.mapTo(win, b.rect().topLeft()).y() for b in row2]
    xs1 = [b.mapTo(win, b.rect().topLeft()).x() for b in row1]
    xs2 = [b.mapTo(win, b.rect().topLeft()).x() for b in row2]
    assert max(ys1) - min(ys1) <= 2 and max(ys2) - min(ys2) <= 2
    assert max(ys1) < min(ys2)
    assert xs1 == sorted(xs1) and xs2 == sorted(xs2)

    # ---- 우상단: 현황 3단 + 램프 + 초대형 LED 중량판 ------------------------
    assert win.status_col.isVisible()
    assert win.mini_waiting.text() == "0건"
    assert win.mini_done.text() == "0건"
    assert win.mini_net.text() == "0 kg"
    stat_labels = [lb.text() for lb in win.status_col.findChildren(QLabel)]
    assert "체류차량 수" in stat_labels
    assert "금일 계량수" in stat_labels
    assert "금일 계량 총량" in stat_labels
    # 램프 박스: TX/RX + 연결·ST·US·OL 원형 램프
    assert win.lamps.isVisible()
    assert win.lamps.conn_text.text() == "미연결"
    assert set(win.lamps._dots.keys()) == {"conn", "ST", "US", "OL"}
    assert all(not v for v in win.lamps._lamp_on.values())
    assert win.lamps.tx_value.text() == "0" and win.lamps.rx_value.text() == "0"
    # LED 중량판
    assert win.banner.isVisible()
    assert win.banner.weight_label.text() == "0"
    assert win.banner.unit_label.text() == "kg"
    assert win.banner.entry_label.text() == "차량대기"
    assert win.banner.state_label.text() == "대기"
    assert win.banner.badge is win.banner.state_label

    # ---- 우측 3단 세로 순서: (현황·램프·LED) → 체류차량 → 계량완료내역 --------
    by = win.banner.mapTo(win, win.banner.rect().topLeft()).y()
    wy = win.waiting_table.mapTo(win, win.waiting_table.rect().topLeft()).y()
    dy = win.done_table.mapTo(win, win.done_table.rect().topLeft()).y()
    assert by < wy < dy
    assert by < win.first_btn.mapTo(win, win.first_btn.rect().topLeft()).y()

    # 좌우 분할 비율 (약 좌 25% : 우 75%)
    left_w = win.vehicle_panel.width()
    right_w = win.right_panel.width()
    ratio = left_w / float(left_w + right_w)
    assert 0.20 <= ratio <= 0.32, ratio

    # ---- 체류차량 영역 ------------------------------------------------------
    assert WAITING_HEADERS == [
        "No", "공차일자", "시간", "차량번호", "중량", "거래처", "품목", "기사명",
    ]
    assert win.waiting_table.columnCount() == len(WAITING_HEADERS)
    assert [win.waiting_table.horizontalHeaderItem(i).text() for i in range(8)] == WAITING_HEADERS
    assert win.waiting_table.rowCount() == 0
    assert "체류차량" in win.waiting_vertical_label.text().replace("\n", "")
    assert win.waiting_edit_btn.text() == "차량정보 수정"
    assert win.waiting_delete_btn.text() == "공차 데이터 삭제"
    assert win.waiting_refresh_btn.text() == "새로고침"

    # ---- 계량완료내역 영역 ---------------------------------------------------
    assert DONE_HEADERS == [
        "No", "계량일자", "차량번호", "공차시간", "공차중량",
        "영차시간", "영차중량", "실중량", "거래처", "품목",
    ]
    assert win.done_table.columnCount() == len(DONE_HEADERS)
    assert [win.done_table.horizontalHeaderItem(i).text() for i in range(10)] == DONE_HEADERS
    assert "계량완료내역" in win.done_vertical_label.text().replace("\n", "")
    assert win.done_edit_btn.text() == "차량정보 수정"
    assert win.done_reprint_btn.text() == "전표 재발행"
    assert win.done_delete_btn.text() == "삭제"
    assert win.done_search_btn.text() == "조회"
    assert win.done_excel_btn.text() == "엑셀"
    assert win.range_from.date().toString("yyyy-MM-dd") == datetime.now().strftime("%Y-%m-%d")
    assert win.range_to.date().toString("yyyy-MM-dd") == datetime.now().strftime("%Y-%m-%d")

    # ---- 맨 아래 상태바: CI-200 연결 배지 · 체류 데이터 · 실시간 시계 ---------
    assert win.conn_badge.text() == "미연결"
    assert win.conn_badge.property("state") == "off"
    assert win.status_waiting.text() == "체류 데이터 0건"
    assert re.match(r"^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$", win.clock_label.text())
    assert win.clock_label.text()[:10] == datetime.now().strftime("%Y-%m-%d")
    assert win.print_format_combo.currentData() == "A4"

    # ---- 단가·금액은 어디에도 없다 ------------------------------------------
    for h in WAITING_HEADERS + DONE_HEADERS:
        assert "금액" not in h and "단가" not in h
    assert not hasattr(win, "price_edit")
    assert not hasattr(win, "card_amount")
    assert not hasattr(win, "set_price_unit")
    assert "금액" not in win.sel_label.text()

    # ---- 이전 빠른 선택/오늘 품목별 집계 패널은 정리됨 ------------------------
    for attr in ("quick_panel", "today_panel", "today_table", "quick_body"):
        assert not hasattr(win, attr), attr

    # ---- 보고서/검색 표 · 환경설정 -------------------------------------------
    assert win.report_table.columnCount() == len(DONE_HEADERS)
    assert "검색 결과가 없습니다" in win.summary_label.text()
    assert win.set_company.text() == "전자저울 전북총판"
    assert win.set_bizno.text() == "604-09-45608"


# =========================================================================== #
# 2. 시뮬레이터 · LED 중량판/램프 · 상태바 배지 · ST 가드
# =========================================================================== #
def test_simulator_banner_states_and_st_guard(gui):
    app, win, db, spy = gui

    win.comm.sim_btn.setChecked(True)
    assert win._sim is not None
    assert win.comm.sim_bar.isVisible() is True
    assert win.comm.sim_bar.isEnabled() is True
    assert pump(app, lambda: win._last_frame is not None), "시뮬레이터 프레임이 도착하지 않음"
    assert pump(app, lambda: win.conn_badge.text() == "정상", timeout=2.0)
    assert win.conn_badge.property("state") == "on"
    assert win.lamps.conn_text.text() == "연결됨"
    assert win.lamps._lamp_on["conn"] is True
    assert win.lamps._lamp_on["ST"] is True
    assert win.lamps.rx_count > 0 and win.lamps.tx_count > 0
    assert win.lamps.rx_value.text() == f"{win.lamps.rx_count:,}"
    assert win.banner.weight_label.text() == "0"
    assert win.banner.state_label.text() == "중량안정"
    assert win.banner.entry_label.text() == "차량대기"
    assert win.status_waiting.text() == "체류 데이터 0건"

    # 과부하(OL) -> LED 판 과부하, OL 램프, 저장 거부
    win.comm.sim_overload_btn.setChecked(True)
    assert pump(app, lambda: win._last_frame.status == "OL", timeout=3.0)
    assert win.banner.state_label.text() == "과부하"
    assert win.banner.entry_label.text() == "차량진입"
    assert win.banner.weight_label.text() == "--"
    assert win.lamps._lamp_on["OL"] is True and win.lamps._lamp_on["ST"] is False
    win.vehicle_edit.setText("55나2222")
    win._on_save_first()
    assert spy.last("warning") is not None and "과부하" in spy.last("warning")[1]
    assert db.count_waiting() == 0

    # 불안정(US) -> LED 판 불안정, US 램프, 저장 거부
    win.comm.sim_unstable_btn.setChecked(True)
    assert win.comm.sim_overload_btn.isChecked() is False
    assert pump(app, lambda: win._last_frame.status == "US", timeout=3.0)
    assert win.banner.state_label.text() == "불안정"
    assert win.lamps._lamp_on["US"] is True and win.lamps._lamp_on["OL"] is False
    win._on_save_first()
    assert "불안정" in spy.last("warning")[1]
    assert db.count_waiting() == 0

    # 영점 -> ST 0, 차량대기
    win._on_sim_zero()
    assert pump(
        app,
        lambda: win._last_frame.status == "ST" and float(win._last_frame.weight) == 0.0,
        timeout=3.0,
    )
    assert win.banner.weight_label.text() == "0"
    assert win.banner.state_label.text() == "중량안정"
    assert win.banner.entry_label.text() == "차량대기"

    # 15,000 kg 진입 -> LED "15,000" + 차량진입 + 1차 칸 실시간 연동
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
    assert win.banner.unit_label.text() == "kg"
    assert win.banner.state_label.text() == "중량안정"
    assert win.banner.entry_label.text() == "차량진입"
    assert win.first_weight_edit.text() == "15,000"
    assert re.match(r"^\d{2}:\d{2}:\d{2}$", win.first_time_edit.text())
    assert re.match(r"^\d{2}:\d{2}:\d{2}$", win.second_time_edit.text())
    assert win.second_weight_edit.text() == "15,000"

    # 시뮬레이터 끄면 조작 줄 숨김 + LED 판/램프/배지 초기화
    win.comm.sim_btn.setChecked(False)
    pump(app, timeout=0.1)
    assert win._sim is None
    assert win.comm.sim_bar.isVisible() is False
    assert win.comm.sim_bar.isEnabled() is False
    assert win.banner.weight_label.text() == "0"
    assert win.banner.state_label.text() == "대기"
    assert win.banner.entry_label.text() == "차량대기"
    assert win.first_weight_edit.text() == "--"
    assert win.conn_badge.text() == "미연결"
    assert win.lamps.conn_text.text() == "미연결"
    assert win.lamps._lamp_on["conn"] is False and win.lamps._lamp_on["ST"] is False

    # 연결이 없을 때 저장하면 경고 후 중단
    n_before = len(spy.calls)
    win.vehicle_edit.setText("55나2222")
    win._on_save_first()
    assert len(spy.calls) == n_before + 1 and spy.last("warning")[1] == "중량 없음"


# =========================================================================== #
# 3. 1차 저장 -> 2차 완료 (감량) 전체 흐름
# =========================================================================== #
def test_full_flow_first_second_with_loss(gui):
    app, win, db, spy = gui

    win.comm.sim_btn.setChecked(True)
    assert pump(app, lambda: win._last_frame is not None)
    win._sim.truck_duration = 0.15
    _stable_at(app, win, 15000)

    # 입력 폼
    win.vehicle_edit.setText("82가1234")
    win.customer_edit.setText("한국철강")
    win.item_edit.setText("고철")
    win.driver_edit.setText("김기사")
    win.note_edit.setText("1번 창고")

    # ---- 1차 저장 ------------------------------------------------------------
    win._on_save_first()
    assert db.count_waiting() == 1
    rec = db.get_waiting()[0]
    assert rec["vehicle_no"] == "82가1234" and rec["customer"] == "한국철강"
    assert rec["driver"] == "김기사"
    assert rec["first_weight"] == 15000.0 and rec["status"] == "WAITING"
    assert win.waiting_table.rowCount() == 1
    assert win.waiting_table.item(0, 0).text() == "1"
    assert win.waiting_table.item(0, 1).text() == datetime.now().strftime("%Y-%m-%d")
    assert re.match(r"^\d{2}:\d{2}:\d{2}$", win.waiting_table.item(0, 2).text())
    assert win.waiting_table.item(0, 3).text() == "82가1234"
    assert win.waiting_table.item(0, 4).text() == "15,000"
    assert win.waiting_table.item(0, 5).text() == "한국철강"
    assert win.waiting_table.item(0, 6).text() == "고철"
    assert win.mini_waiting.text() == "1건"
    assert win.status_waiting.text() == "체류 데이터 1건"
    assert "2차 계량 대상" in win.sel_label.text()
    assert win.first_weight_edit.text() == "15,000"
    assert "82가1234" in win._comp_vehicle_model.stringList()

    # ---- 출차 중량 5,000 kg (ST) -> 2차 칸·실중량 미리보기 -------------------
    _stable_at(app, win, 5000)
    assert win.second_weight_edit.text() == "5,000"
    assert win.net_label.text() == "10,000 kg"
    assert win.loss_weight_label.text() == "0 kg"

    # 감량 10% -> 감량중량 1,000 kg, 실중량 9,000 kg
    win.loss_pct_edit.setText("10")
    pump(app, timeout=0.05)
    assert win.loss_weight_label.text() == "1,000 kg"
    assert win.net_label.text() == "9,000 kg"

    # ---- 2차 완료 ------------------------------------------------------------
    win._on_complete_second()
    assert spy.last("question") is not None
    qtext = spy.last("question")[2]
    assert "실중량" in qtext and "9,000" in qtext and "감량" in qtext
    assert "금액" not in qtext and "단가" not in qtext
    done = db.search_done()
    assert len(done) == 1
    done = done[0]
    assert done["id"] == rec["id"] and done["status"] == "DONE"
    assert done["second_weight"] == 5000.0
    assert done["loss_pct"] == 10.0 and done["loss_weight"] == 1000.0
    assert done["net_weight"] == 9000.0
    assert done["amount"] == 0 and done["single_shot"] == 0
    assert done["note"] == "1번 창고"
    assert db.count_waiting() == 0

    # 화면: 체류차량 0건 / 계량완료내역 1건 / 현황 3단
    assert win.waiting_table.rowCount() == 0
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
    assert "완료 기록" in win.sel_label.text()
    assert "금액" not in win.sel_label.text()
    # 완료된 확정값이 폼에 그대로 표시된다
    assert win.first_weight_edit.text() == "15,000"
    assert win.second_weight_edit.text() == "5,000"
    assert win.loss_pct_edit.text() == "10"
    assert win.loss_weight_label.text() == "1,000 kg"
    assert win.net_label.text() == "9,000 kg"
    assert win.second_time_edit.text() != "--:--:--"

    # 보고서/검색 탭에도 바로 반영된다 (오늘 범위)
    win.date_from.setDate(win.date_to.date().addDays(-7))
    win._on_report_search(silent=True)
    assert win.report_table.rowCount() == 1
    assert "완료 1건" in win.summary_label.text()
    assert "실중량 합계 9,000 kg" in win.summary_label.text()
    assert "금액" not in win.summary_label.text()

    # ---- 같은 차량으로 1차를 또 누르면 "2차로 완료할까요?" --------------------
    rid2 = db.save_first_weighing("11가1111", 5000, customer="군산골재", item="모래", unit="kg")
    win.loss_pct_edit.setText("0")
    win.vehicle_edit.setText("11가1111")
    win.customer_edit.setText("군산골재")
    win.item_edit.setText("모래")
    _stable_at(app, win, 2000)
    n_q = len([c for c in spy.calls if c[0] == "question"])
    win._on_save_first()
    qs = [c for c in spy.calls if c[0] == "question"][n_q:]
    assert any(c[1] == "미출차 기록 있음" for c in qs)
    assert qs[-1][1] == "2차 계량 완료 확인"
    rec2 = db.get(rid2)
    assert rec2["status"] == "DONE" and rec2["net_weight"] == 3000.0
    assert win.done_table.rowCount() == 2
    assert win.mini_done.text() == "2건"


# =========================================================================== #
# 4. 체류차량·계량완료내역 표 클릭, 수정/삭제, 키보드 F1/F2/F3
# =========================================================================== #
def test_waiting_done_rows_edit_delete_and_function_keys(gui):
    app, win, db, spy = gui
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

    # 체류차량 표: 최신 1차가 위 (No 1 = 77다3333), 두 건
    assert win.waiting_table.rowCount() == 2
    assert win.waiting_table.item(0, 3).text() == "77다3333"
    assert win.waiting_table.item(0, 4).text() == "18,500"
    assert win.waiting_table.item(1, 3).text() == "82가1234"
    assert re.match(r"^\d{2}:\d{2}:\d{2}$", win.waiting_table.item(1, 2).text())
    assert win.mini_waiting.text() == "2건"
    assert win.mini_done.text() == "2건"
    assert win.status_waiting.text() == "체류 데이터 2건"
    # 금일 실중량 = 24,800 + 8,500*0.95=8,075 → 32,875
    assert win.mini_net.text() == "32,875 kg"

    # 계량완료내역 표: 최신 완료가 위, 감량 5% 반영된 실중량
    assert win.done_table.rowCount() == 2
    assert win.done_table.item(0, 2).text() == "64바5555"
    assert win.done_table.item(0, 4).text() == "12,400"
    assert win.done_table.item(0, 6).text() == "3,900"
    assert win.done_table.item(0, 7).text() == "8,075"
    assert win.done_table.item(0, 8).text() == "익산산업"
    assert win.done_table.item(0, 9).text() == "알루미늄"
    assert win.done_table.item(1, 2).text() == "11가1111"
    assert win.done_table.item(1, 7).text() == "24,800"

    # 체류차량 행 클릭 -> 왼쪽 폼에 자동 로드 + 2차 대상 선택
    win._on_waiting_clicked(1, 0)
    assert win.vehicle_edit.text() == "82가1234"
    assert win.customer_edit.text() == "한국철강"
    assert win.item_edit.text() == "고철"
    assert win.first_weight_edit.text() == "25,000"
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
    from ui.main_window import _EditDialog
    rec_r2 = db.get(r2)
    dlg = _EditDialog(rec_r2, win)
    assert dlg.values()["loss_pct"] == 10.0
    dlg.w1.setText("abc")
    assert dlg.values() is None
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

    # F1 키: 시뮬레이터 없이(중량 없음) 경고가 뜨는지 -> 키 이벤트가 _on_save_first 로 연결
    n_before = len(spy.calls)
    win.keyPressEvent(QKeyEvent(QEvent.Type.KeyPress, Qt.Key.Key_F1, Qt.KeyboardModifier.NoModifier))
    assert len(spy.calls) == n_before + 1 and spy.last("warning")[1] == "중량 없음"
    # F3: 선택 없음이면 안내
    win._clear_form()
    win.keyPressEvent(QKeyEvent(QEvent.Type.KeyPress, Qt.Key.Key_F3, Qt.KeyboardModifier.NoModifier))
    assert spy.last("information")[1] == "전표 출력"


# =========================================================================== #
# 5. 수기 계량 · 1회 단발 계량 (저울 없이)
# =========================================================================== #
def test_manual_input_and_single_shot(gui):
    app, win, db, spy = gui

    # 수기 계량 ON -> 1차/2차 중량 칸이 편집 가능해진다
    win.manual_btn.setChecked(True)
    assert win.manual_btn.isChecked() is True
    assert win.first_weight_edit.isReadOnly() is False
    assert win.second_weight_edit.isReadOnly() is False
    assert win.first_weight_edit.property("manual") == "true"

    win.vehicle_edit.setText("33가3333")
    win.customer_edit.setText("전주철강")
    win.item_edit.setText("고철")
    win.first_weight_edit.setText("12,000")
    win._on_save_first()
    assert db.count_waiting() == 1
    rec = db.get_waiting()[0]
    assert rec["first_weight"] == 12000.0 and rec["vehicle_no"] == "33가3333"
    assert win.mini_waiting.text() == "1건"
    assert win.first_weight_edit.text() == "12,000"   # 저장된 값으로 정리

    win.second_weight_edit.setText("2,000")
    win.loss_pct_edit.setText("0")
    pump(app, timeout=0.05)
    assert win.net_label.text() == "10,000 kg"

    win._on_complete_second()
    assert spy.last("question") is not None
    done = db.get(rec["id"])
    assert done["status"] == "DONE" and done["first_weight"] == 12000.0
    assert done["second_weight"] == 2000.0 and done["net_weight"] == 10000.0
    assert win.done_table.rowCount() == 1
    assert win.done_table.item(0, 4).text() == "12,000"
    assert win.done_table.item(0, 6).text() == "2,000"
    assert win.done_table.item(0, 7).text() == "10,000"

    # ---- 1회 단발 계량: 현재 중량(수기 1차 칸) 그대로 단발 저장 + 감량 5% ----
    win._clear_form()
    win.vehicle_edit.setText("44라4444")
    win.customer_edit.setText("군산골재")
    win.item_edit.setText("모래")
    win.first_weight_edit.setText("8,000")
    win.loss_pct_edit.setText("5")
    pump(app, timeout=0.05)
    assert win.loss_weight_label.text() == "400 kg"
    assert win.net_label.text() == "7,600 kg"
    win._on_single_shot()
    assert spy.last("information")[1] == "1회 단발 계량 저장 완료"
    rows = [r for r in db.search_done() if r["vehicle_no"] == "44라4444"]
    assert len(rows) == 1
    s = rows[0]
    assert s["single_shot"] == 1 and s["status"] == "DONE"
    assert s["first_weight"] == 8000.0 and s["second_weight"] == 0.0
    assert s["loss_pct"] == 5.0 and s["loss_weight"] == 400.0
    assert s["net_weight"] == 7600.0
    # 표: 영차중량 칸은 '1회', 공차중량/실중량 표기
    assert win.done_table.rowCount() == 2
    row0 = [win.done_table.item(0, c).text() for c in range(len(DONE_HEADERS))]
    assert row0[2] == "44라4444" and row0[4] == "8,000"
    assert row0[6] == "1회" and row0[7] == "7,600"
    assert win.mini_done.text() == "2건"
    # 단발 기록은 폼에서도 2차 중량 '1회' 로 표시된다
    assert win.second_weight_edit.text() == "1회"
    assert win.net_label.text() == "7,600 kg"

    # 차량번호 없이 1회/1차는 경고
    win._clear_form()
    win.first_weight_edit.setText("5,000")
    win._on_single_shot()
    assert spy.last("warning")[1] == "차량번호"
    win._on_save_first()
    assert spy.last("warning")[1] == "차량번호"

    # 수기 계량 OFF -> 다시 읽기전용
    win.manual_btn.setChecked(False)
    assert win.first_weight_edit.isReadOnly() is True
    assert win.second_weight_edit.isReadOnly() is True
    assert win.first_weight_edit.text() == "--"

    # 단발 기록 계량표 HTML: 2차 '-', 감량 표시, 금액 없음
    rec_s = db.get(rows[0]["id"])
    win._current_record = rec_s
    html, fmt = win._build_ticket(rec_s)
    assert "1회 단발 계량" in html and "5%" in html
    assert "금액" not in html and "단가" not in html


# =========================================================================== #
# 6. 보고서/검색 탭 · 엑셀 · 계량표/PDF · 환경설정 저장 · 타이틀 회사명 반영
# =========================================================================== #
def test_report_tab_excel_ticket_pdf_and_settings(gui, tmp_path):
    app, win, db, spy = gui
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

    # ---- 계량표 HTML / 양식 전환 / PDF --------------------------------------
    win._current_record = db.get(r1)
    html, fmt = win._build_ticket(win._current_record)
    assert fmt == "A4" and "82가1234" in html and "13,950.0" in html
    assert "감량" in html and "10%" in html and "1,550.0" in html
    assert "금액" not in html and "단가" not in html
    win.print_format_combo.setCurrentIndex(1)     # 80mm
    pump(app, timeout=0.05)
    assert win.db.get_setting("print_format") == "80mm"
    html80, fmt80 = win._build_ticket(win._current_record)
    assert fmt80 == "80mm" and "80mm auto" in html80 and "13,950.0 kg" in html80
    assert "감량" in html80 and "금액" not in html80 and "단가" not in html80

    from exporter import html_to_pdf
    pdf_a4 = tmp_path / "ticket_a4.pdf"
    pdf_80 = tmp_path / "ticket_80mm.pdf"
    win.print_format_combo.setCurrentIndex(0)
    pump(app, timeout=0.05)
    html_a4, _ = win._build_ticket(win._current_record)
    win.print_format_combo.setCurrentIndex(1)
    pump(app, timeout=0.05)
    html80, _ = win._build_ticket(win._current_record)
    html_to_pdf(html_a4, str(pdf_a4), "A4")
    html_to_pdf(html80, str(pdf_80), "80mm")
    assert pdf_a4.exists() and pdf_a4.stat().st_size > 800
    assert pdf_80.exists() and pdf_80.stat().st_size > 800
    assert pdf_a4.read_bytes()[:4] == b"%PDF"
    assert pdf_80.read_bytes()[:4] == b"%PDF"
    win.print_format_combo.setCurrentIndex(0)
    pump(app, timeout=0.05)

    # 목록 HTML (보고서 검색 결과 2건)
    from exporter import build_list_html
    html_list = build_list_html(win._search_results, db.get_settings())
    assert "금액" not in html_list and "단가" not in html_list
    assert html_list.count("<th>") == 10

    # ---- 엑셀 내보내기 (파일 대화상자 대신 exporter 직접) --------------------
    from exporter import export_excel
    xlsx = tmp_path / "out.xlsx"
    export_excel(win._search_results, str(xlsx), win.db.get_settings())
    assert xlsx.exists() and xlsx.stat().st_size > 3000

    # ---- 환경설정 저장 + 타이틀 배너 회사명 반영 -------------------------------
    win.tab_bar.setCurrentIndex(2)
    pump(app, timeout=0.1)
    assert win.stack.currentIndex() == 2
    win.set_company.setText("전자저울 전북총판")
    win.set_phone.setText("063-717-5033")
    win.set_prefix.setText("WB")
    win.set_ticket_note.setText("계량 후 이상이 있으면 즉시 연락 바랍니다.")
    win._on_save_settings()
    assert win.db.get_setting("weigh_prefix") == "WB"
    assert win.db.get_setting("phone") == "063-717-5033"
    assert win.db.next_weigh_no().startswith("WB-")
    assert win.print_format_combo.currentData() == win.db.get_setting("print_format")
    assert win.title_label.text() == "전자저울 전북총판 차량계량 관리 시스템"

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
