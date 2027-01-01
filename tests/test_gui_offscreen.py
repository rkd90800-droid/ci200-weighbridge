# -*- coding: utf-8 -*-
"""PySide6 GUI 헤드리스(offscreen) 테스트 — 「계량 관리 V8.0」 화면.

실제 모니터 없이 창을 만들고 시뮬레이터 프레임을 받아 다음을 확인한다.
  · 창 제목·메뉴(파일/기초자료/계량 현황)·좌 34% : 우 66% 배치
  · 좌측 「1차 계량」/「계량 완료」 표 머리글과 내용
  · 우측 3단 중량판(1차/2차/실 중량) · 2열 폼(분홍 칸 4개) · 버튼 2줄
  · 맨 아래 검정 LED 판(노란 중량 · 빨간 7세그먼트 · 시계 · 안정등 · 트럭)
  · F5/F6/F7/F4/F8/P 단축키와 각 버튼 동작, show_price(단가·금액) 토글,
    차량등록·배차선택·2차->1차·1차삭제, 보고서/환경설정/통신 대화상자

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

from PySide6.QtCore import QDate, QEvent, Qt  # noqa: E402
from PySide6.QtGui import QKeyEvent  # noqa: E402
from PySide6.QtTest import QTest  # noqa: E402
from PySide6.QtWidgets import QApplication, QLabel, QMessageBox  # noqa: E402

import exporter  # noqa: E402
from database import Database  # noqa: E402
from ui.main_window import (  # noqa: E402
    DONE_HEADERS, PRICE_HEADERS, WAITING_HEADERS, MainWindow,
    _DispatchDialog, _EditDialog, _VehicleDialog,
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
    win.resize(1280, 760)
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


def _fill_pink(win, vehicle="82가1234", company="한국철강", item="고철", customer="한국철강"):
    win.vehicle_edit.setText(vehicle)
    win.company_edit.setText(company)
    win.item_edit.setText(item)
    win.customer_edit.setText(customer)


# =========================================================================== #
# 1. 화면 배치 — 사진(계량 관리 V8.0)과 같은 구조·라벨·색·버튼
# =========================================================================== #
def test_mainwindow_layout_v8(gui):
    app, win, db, spy = gui

    # ---- 창 제목 · 메뉴 3개 -----------------------------------------------
    assert win.windowTitle() == "계량 관리 V8.0"
    menus = win.menuBar().actions()
    assert [m.text() for m in menus] == ["파일(&F)", "기초자료(&I)", "계량 현황(&T)"]

    file_items = [a.text() for a in win.menu_file.actions() if not a.isSeparator()]
    assert file_items == ["통신 설정 / 연결...", "환경설정...", "시뮬레이터 켜기/끄기", "종료"]
    base_items = [a.text() for a in win.menu_base.actions() if not a.isSeparator()]
    assert base_items == ["차량등록..."]
    status_items = [a.text() for a in win.menu_status.actions() if not a.isSeparator()]
    assert status_items == ["보고서 / 기간조회 / 엑셀...", "계근표 미리보기 / PDF", "계근표 PDF로 저장..."]
    assert win.act_sim.isCheckable()

    # ---- 좌측 상단 「1차 계량」 표 -----------------------------------------
    assert WAITING_HEADERS == ["일자", "시간1", "차량 번호", "중량", "승원"]
    assert win.waiting_header.text() == "1차 계량"
    assert win.waiting_header.objectName() == "paneHeader"
    assert win.waiting_table.objectName() == "classicTable"
    assert win.waiting_table.columnCount() == 5
    assert [win.waiting_table.horizontalHeaderItem(i).text() for i in range(5)] == WAITING_HEADERS
    assert win.waiting_table.rowCount() == 0
    assert win.waiting_table.verticalHeader().isVisible() is True

    # ---- 좌측 하단 「계량 완료」 표 -----------------------------------------
    assert DONE_HEADERS == ["시간2", "순번", "차량번호", "1차중량", "2차중량", "실중량"]
    assert win.done_header.text() == "계량 완료"
    assert win.done_table.columnCount() == 6
    assert [win.done_table.horizontalHeaderItem(i).text() for i in range(6)] == DONE_HEADERS
    assert win.done_table.rowCount() == 0

    # ---- 우측 상단 3단 중량판 ----------------------------------------------
    bars = [win.weight_first_bar, win.weight_second_bar, win.weight_net_bar]
    assert [b.label.text() for b in bars] == ["1차 중량", "2차 중량", "실 중량"]
    assert all(b.objectName() == "weightBar" for b in bars)
    assert all(b.weight_edit.objectName() == "weightValue" for b in bars)
    assert all(b.unit_label.text() == "KG" for b in bars)
    assert win.first_weight_edit.text() == "0"
    assert win.second_weight_edit.text() == "0"
    assert win.net_value_edit.text() == "0"
    assert win.first_weight_edit.isReadOnly() is True
    assert win.second_weight_edit.isReadOnly() is True
    assert win.net_value_edit.isReadOnly() is True
    y1, y2, y3 = (_xy(win, b)[1] for b in bars)
    assert y1 < y2 < y3

    # ---- 우측 중단 입력 폼 --------------------------------------------------
    labels = [lb.text() for lb in win.findChildren(QLabel)]
    for text in ("일 자", "1차 시간", "2차 시간", "차량 번호", "소속 회사", "품 명",
                 "거 래 처", "감량(kg)", "담당자", "비 고", "운전자", "순 번",
                 "탑승 인원", "입/출구분"):
        assert text in labels, text
    for e in (win.vehicle_edit, win.company_edit, win.item_edit, win.customer_edit):
        assert e.objectName() == "pinkEdit"
        assert e.isVisible() and not e.isReadOnly()
    from ui.style import STYLE
    assert "QLineEdit#pinkEdit" in STYLE and "#f6dde2" in STYLE
    assert "#9eb8e2" in STYLE and "#1b358f" in STYLE and "#f4f5dc" in STYLE

    for e in (win.driver_edit, win.seq_edit, win.loss_kg_edit, win.passengers_edit):
        assert e.isVisible() and e.isReadOnly() is False
    assert win.first_time_edit.isReadOnly() is True
    assert win.second_time_edit.isReadOnly() is True
    assert win.date_edit.date().toString("yyyy-MM-dd") == datetime.now().strftime("%Y-%m-%d")
    assert win.loss_kg_edit.text() == "0"
    assert win.passengers_edit.text() == "0"
    assert win.direction_combo.currentText() == "입고"
    assert [win.direction_combo.itemText(i) for i in range(win.direction_combo.count())] == ["입고", "출고"]
    assert win.manager_combo.isEditable()
    assert win.note_edit.toPlainText() == ""

    # ---- 우측 하단 버튼 2줄 --------------------------------------------------
    row1 = [win.first_btn, win.second_btn, win.single_btn, win.cancel_btn, win.manual_btn]
    row2 = [win.dispatch_btn, win.revert_btn, win.delete_first_btn, win.vehicle_btn, win.slip_btn]
    assert [b.text() for b in row1] == ["1차(F5)", "2차(F6)", "1회(F7)", "취소(F4)", "수동"]
    assert [b.text() for b in row2] == ["배차선택", "2차->1차", "1차삭제", "차량등록", "전표(P)"]
    assert win.manual_btn.isCheckable() and win.manual_btn.isChecked() is False
    assert all(b.objectName() == "classicBtn" for b in row1 + row2)
    assert all(b.isVisible() for b in row1 + row2)
    ys1 = [_xy(win, b)[1] for b in row1]
    ys2 = [_xy(win, b)[1] for b in row2]
    xs1 = [_xy(win, b)[0] for b in row1]
    xs2 = [_xy(win, b)[0] for b in row2]
    assert max(ys1) - min(ys1) <= 2 and max(ys2) - min(ys2) <= 2
    assert max(ys1) < min(ys2)
    assert xs1 == sorted(xs1) and xs2 == sorted(xs2)
    assert win.measure_btn.text() == "계량(F8)"
    assert win.measure_btn.isVisible()

    # ---- 단축키 ------------------------------------------------------------
    assert win.shortcut_first.key().toString() == "F5"
    assert win.shortcut_second.key().toString() == "F6"
    assert win.shortcut_single.key().toString() == "F7"
    assert win.shortcut_cancel.key().toString() == "F4"
    assert win.shortcut_measure.key().toString() == "F8"
    assert win.shortcut_print.key().toString() == "Ctrl+P"
    assert all(sc.isEnabled() for sc in win._shortcuts)

    # ---- 맨 아래 검정 LED 판 ------------------------------------------------
    led = win.led_bar
    assert led.isVisible()
    assert led.title_label.text() == "중량"
    assert led.weight_text() == "0"
    assert re.match(r"^\d{2}-\d{2} \d{2}:\d{2}:\d{2}$", led.time_display.text())
    assert led.time_display.text()[:5] == datetime.now().strftime("%m-%d")
    assert led.mode_label.text() == "CI-200"
    assert led.state_label.text() == "대기"
    assert led.truck.isVisible()

    # ---- 배치 비율 · 위아래 순서 ---------------------------------------------
    wtx, wty = _xy(win, win.waiting_table)
    dtx, dty = _xy(win, win.done_table)
    fpx, fpy = _xy(win, win.vehicle_edit)
    bx, by = _xy(win, win.first_btn)
    lx, ly = _xy(win, led)
    assert wty < dty and dty < by              # 1차 계량 → 계량 완료 → 버튼
    assert wtx == dtx and wtx < fpx            # 좌측 두 표가 같은 열, 폼은 오른쪽
    assert fpy < by < ly                       # 폼 → 버튼 → LED 판
    left_w = win.left_panel.width()
    right_w = win.right_panel.width()
    ratio = left_w / float(left_w + right_w)
    assert 0.32 <= ratio <= 0.37, ratio
    # 우측 3단 중량판이 폼 위에 있다
    assert _xy(win, win.weight_first_bar)[1] < _xy(win, win.vehicle_edit)[1]

    # ---- 단가·금액은 기본 숨김(show_price=OFF) ------------------------------
    assert win.show_price is False
    assert all(not w.isVisible() for w in win.price_widgets)
    assert win.unit_price_edit.isVisible() is False
    assert win.amount_label.isVisible() is False
    # 파란 라벨(단 가 / 금 액)도 함께 숨겨 빈 라벨 칸이 남지 않는다
    price_labels = [lb for lb in win.findChildren(QLabel) if lb.text() in ("단 가", "금 액")]
    assert len(price_labels) == 2
    assert win.unit_price_label in price_labels and win.amount_title_label in price_labels
    assert all(not lb.isVisible() for lb in price_labels)
    assert win.done_table.columnCount() == 6
    assert win.report_table.columnCount() == 6
    for h in WAITING_HEADERS + DONE_HEADERS:
        assert "금액" not in h and "단가" not in h

    # ---- 기본 설정값 ---------------------------------------------------------
    assert db.get_setting("print_format") == "A4_3"
    assert win.print_format_combo.currentData() == "A4_3"
    assert win.set_show_price.isChecked() is False
    assert win.set_auto_print.isChecked() is True
    assert win.auto_print is True
    assert win.set_company.text() == "전자저울 전북총판"
    assert "검색 결과가 없습니다" in win.summary_label.text()

    # ---- 새 설정 기본값: 불안정(US) 계량 허용 · 차량번호 클릭 목록 (둘 다 기본 ON) ----
    assert db.get_setting("allow_unstable") == "1"
    assert db.get_setting("vehicle_popup_enabled") == "1"
    assert win.allow_unstable is True and win.vehicle_popup_enabled is True
    assert win.set_allow_unstable.isChecked() is True
    assert win.set_vehicle_popup.isChecked() is True
    assert "불안정(US) 상태에서도 계량 허용" == win.set_allow_unstable.text()
    assert "차량번호 클릭 시 저장 목록 자동 표시" == win.set_vehicle_popup.text()

    # 통신 조작부는 대화상자 안에만 있다 (메인 화면 사진에는 없음)
    assert win.comm.sim_btn.isVisible() is False
    win.open_comm_dialog()
    pump(app, timeout=0.05)
    assert win.comm_dialog.isVisible()
    assert win.comm.port_combo.isVisible()
    assert win.comm.baud_combo.currentText() == "9600"
    assert win.comm.sim_bar.isVisible() is False
    win.comm_close_btn.click()
    assert win.comm_dialog.isVisible() is False


# =========================================================================== #
# 2. 모드(F5/F6/F7/F4) · 수동 토글 · 분홍 칸 검증 · 시뮬레이터 LED/안정 가드
# =========================================================================== #
def test_modes_validation_and_simulator(gui):
    app, win, db, spy = gui

    # ---- [수동] → 1차/2차 중량 칸 직접 편집 -------------------------------
    win.manual_btn.setChecked(True)
    pump(app, timeout=0.05)
    assert win.first_weight_edit.isReadOnly() is False
    assert win.second_weight_edit.isReadOnly() is False
    assert win.first_weight_edit.property("manual") == "true"
    assert win.weight_first_bar.weight_edit.isReadOnly() is False
    assert win.net_value_edit.isReadOnly() is True      # 실중량은 항상 계산값

    # ---- F5 → 1차 대기 (폼 비움) --------------------------------------------
    win.vehicle_edit.setText("이전차량")
    QTest.keyClick(win, Qt.Key.Key_F5)
    pump(app, timeout=0.05)
    assert win.mode == "first"
    assert win.vehicle_edit.text() == ""

    # ---- 빈 분홍 칸 → 경고 후 저장 안 함 (차량번호 → 품명 → 거래처) ---------
    QTest.keyClick(win, Qt.Key.Key_F8)
    pump(app, timeout=0.05)
    assert spy.last("warning")[1] == "차량번호"
    assert db.count_waiting() == 0
    win.vehicle_edit.setText("82가1234")
    win._on_measure()
    assert spy.last("warning")[1] == "품명"
    win.item_edit.setText("고철")
    win._on_measure()
    assert spy.last("warning")[1] == "거래처"
    win.customer_edit.setText("한국철강")

    # 수동 끄기 → 읽기전용으로 돌아옴
    win.manual_btn.setChecked(False)
    pump(app, timeout=0.05)
    assert win.first_weight_edit.isReadOnly() is True
    assert win.second_weight_edit.isReadOnly() is True
    assert win.first_weight_edit.property("manual") == "false"

    # ---- 저울 중량이 없으면 "중량 없음" -------------------------------------
    n_before = len(spy.calls)
    win._on_measure()
    assert len(spy.calls) == n_before + 1
    assert spy.last("warning")[1] == "중량 없음"
    assert db.count_waiting() == 0

    # ---- F6: 대기 차량 없으면 안내 ------------------------------------------
    QTest.keyClick(win, Qt.Key.Key_F6)
    pump(app, timeout=0.05)
    assert win.mode == "second"
    assert spy.last("information")[1] == "2차 계량"
    assert db.count_waiting() == 0

    # ---- F7: 1회 계량 모드 ---------------------------------------------------
    QTest.keyClick(win, Qt.Key.Key_F7)
    pump(app, timeout=0.05)
    assert win.mode == "single"
    assert win.vehicle_edit.text() == ""        # 폼 비움

    # ---- F4: 취소 → 입력 지우고 1차 대기 -------------------------------------
    win.vehicle_edit.setText("취소차량")
    QTest.keyClick(win, Qt.Key.Key_F4)
    pump(app, timeout=0.05)
    assert win.mode == "first"
    assert win.vehicle_edit.text() == ""

    # ---- 시뮬레이터: LED 판 · 상태 표시 -------------------------------------
    QTest.keyClick(win, Qt.Key.Key_F5)
    pump(app, timeout=0.05)
    _fill_pink(win)
    win.open_comm_dialog()                        # 시뮬레이터 조작부는 통신 설정 안
    pump(app, timeout=0.05)
    win.comm.sim_btn.setChecked(True)
    assert win._sim is not None
    assert win.comm.sim_bar.isVisible() is True
    assert pump(app, lambda: win._last_frame is not None), "시뮬레이터 프레임이 도착하지 않음"
    assert win.led_bar.mode_label.text() == "SIM"
    assert win.led_bar.weight_text() == "0"
    assert win.led_bar.state_label.text() == "안정"
    assert win.act_sim.isChecked() is True

    # 과부하(OL) → LED "----", 상태 "과부하", 계량 거부
    win.comm.sim_overload_btn.setChecked(True)
    assert pump(app, lambda: win._last_frame.status == "OL", timeout=3.0)
    pump(app, timeout=0.1)
    assert win.led_bar.weight_text() == "----"
    assert win.led_bar.state_label.text() == "과부하"
    win._on_measure()
    assert spy.last("warning")[1] == "과부하 (OL)"
    assert db.count_waiting() == 0

    # 불안정(US) → 상태 "불안정" · 기본 설정(allow_unstable=1)에서는 US 중량도 저장된다
    win.comm.sim_unstable_btn.setChecked(True)
    assert win.comm.sim_overload_btn.isChecked() is False
    assert pump(app, lambda: win._last_frame.status == "US", timeout=3.0)
    pump(app, timeout=0.1)
    assert win.led_bar.state_label.text() == "불안정"
    assert win.allow_unstable is True
    n_warn_before = len([c for c in spy.calls if c[0] == "warning"])
    win._on_measure()
    assert db.count_waiting() == 1
    assert "불안정 중량으로 저장됨" in win.status_message
    assert len([c for c in spy.calls if c[0] == "warning"]) == n_warn_before
    # 다음 단계 확인을 위해 저장한 대기 기록을 지우고 1차 대기로 되돌린다
    for r in db.get_waiting():
        db.delete_record(int(r["id"]))
    win._on_cancel()
    pump(app, timeout=0.05)
    assert db.count_waiting() == 0 and win.mode == "first"

    # 영점 → ST 0
    win._on_sim_zero()
    assert pump(
        app,
        lambda: win._last_frame.status == "ST" and float(win._last_frame.weight) == 0.0,
        timeout=3.0,
    )
    pump(app, timeout=0.1)
    assert win.led_bar.weight_text() == "0"

    # 15,000 kg 진입 → LED "15,000" · 1차 중량 칸 실시간 연동
    win.comm.sim_target_combo.setCurrentText("15,000")
    win._sim.truck_duration = 0.15
    win.comm.sim_enter_btn.click()
    assert pump(
        app,
        lambda: win._last_frame.status == "ST" and float(win._last_frame.weight) == 15000.0,
        timeout=4.0,
    ), "15,000 kg 안정 실패"
    pump(app, timeout=0.1)
    assert win.led_bar.weight_text() == "15,000"
    assert win.first_weight_edit.text() == "15,000"
    assert re.match(r"^\d{2}:\d{2}$", win.first_time_edit.text())

    # 시뮬레이터 끄기 → LED 초기화 + CI-200 표시
    win.comm.sim_btn.setChecked(False)
    pump(app, timeout=0.1)
    assert win._sim is None
    assert win.comm.sim_bar.isVisible() is False
    assert win.led_bar.weight_text() == "0"
    assert win.led_bar.state_label.text() == "대기"
    assert win.led_bar.mode_label.text() == "CI-200"
    assert win.act_sim.isChecked() is False
    assert win.first_weight_edit.text() == "0"


# =========================================================================== #
# 3. 전체 흐름: 1차(F5) → 입력 → 계량(F8) → 1차 대기 표 → 클릭(2차) → 계량(F8)
#    → 완료 표 + A4 3연식 계량증명서 자동 출력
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

    # ---- 1차(F5): 폼 비우고 1차 대기 ---------------------------------------
    win.vehicle_edit.setText("이전차량")
    QTest.keyClick(win, Qt.Key.Key_F5)
    pump(app, timeout=0.05)
    assert win.mode == "first" and win.vehicle_edit.text() == ""

    # ---- 분홍 칸 + 추가 정보 입력 → 계량(F8) → 1차 대기 등록 ---------------
    _fill_pink(win)
    win.driver_edit.setText("김기사")
    win.manager_combo.setCurrentText("김담당")
    win.passengers_edit.setText("2")
    win.direction_combo.setCurrentText("입고")
    win.note_edit.setPlainText("1번 창고")
    win.measure_btn.click()
    pump(app, timeout=0.1)

    assert db.count_waiting() == 1
    rec = db.get_waiting()[0]
    assert rec["vehicle_no"] == "82가1234"
    assert rec["company_affil"] == "한국철강"
    assert rec["item"] == "고철" and rec["customer"] == "한국철강"
    assert rec["driver"] == "김기사" and rec["manager"] == "김담당"
    assert rec["passengers"] == 2 and rec["direction"] == "입고"
    assert rec["note"] == "1번 창고"
    assert rec["first_weight"] == 15000.0 and rec["status"] == "WAITING"
    assert rec["seq_no"] == 1
    assert printed == []                       # 1차 저장 때는 출력 없음

    # 「1차 계량」 표 5칸: 일자 | 시간1 | 차량 번호 | 중량 | 승원
    assert win.waiting_table.rowCount() == 1
    row = [win.waiting_table.item(0, c).text() for c in range(5)]
    assert row[0] == datetime.now().strftime("%Y-%m-%d")
    assert re.match(r"^\d{2}:\d{2}:\d{2}$", row[1])
    assert row[2] == "82가1234"
    assert row[3] == "15,000"
    assert row[4] == "2"
    assert win.mode == "second"                # 저장 후 바로 2차 대기로

    # ---- 표에서 차량 클릭 → 폼 채움 + 2차 대기 ------------------------------
    win._clear_form(silent=True)
    win._set_mode("first")
    win.waiting_table.selectRow(0)
    win._on_waiting_clicked(0, 0)
    pump(app, timeout=0.05)
    assert win.mode == "second"
    assert win.vehicle_edit.text() == "82가1234"
    assert win.company_edit.text() == "한국철강"
    assert win.item_edit.text() == "고철"
    assert win.manager_combo.currentText() == "김담당"
    assert win.passengers_edit.text() == "2"
    assert win.first_weight_edit.text() == "15,000"
    assert win._find_target_waiting()["id"] == rec["id"]

    # ---- 출차 중량 5,000 kg (ST) → 2차 칸 · 실중량 미리보기 ------------------
    _stable_at(app, win, 5000)
    assert win.second_weight_edit.text() == "5,000"
    assert win.net_value_edit.text() == "10,000"

    # 감량(kg) 1,000 → 실중량 9,000
    win.loss_kg_edit.setText("1000")
    pump(app, timeout=0.05)
    assert win.net_value_edit.text() == "9,000"

    # ---- 2차(F6) → 계량(F8): 대화상자 없이 완료 + 자동 출력 ----------------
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
    assert done["loss_kg"] == 1000.0 and done["loss_weight"] == 1000.0
    assert done["loss_pct"] == 10.0
    assert done["net_weight"] == 9000.0 and done["amount"] == 0 and done["single_shot"] == 0
    assert done["note"] == "1번 창고"
    assert db.count_waiting() == 0

    # 화면 갱신: 1차 대기 0건, 계량 완료 1건(6칸)
    assert win.waiting_table.rowCount() == 0
    assert win.done_table.rowCount() == 1
    drow = [win.done_table.item(0, c).text() for c in range(6)]
    assert re.match(r"^\d{2}:\d{2}:\d{2}$", drow[0])
    assert drow[1] == "1"
    assert drow[2] == "82가1234"
    assert drow[3] == "15,000"
    assert drow[4] == "5,000"
    assert drow[5] == "9,000"
    assert win.first_weight_edit.text() == "15,000"
    assert win.second_weight_edit.text() == "5,000"
    assert win.net_value_edit.text() == "9,000"
    assert win.mode == "first"

    # 자동 출력 1회 — 기본 양식 A4 3연식(가로) 계량증명서
    assert len(printed) == 1
    fmt, html = printed[0]
    assert fmt == "A4_3"
    assert "[공급자]" in html and "[  보관용  ]" in html and "[공급받는자]" in html
    assert "82가1234" in html and "9,000 kg" in html
    assert "금액" not in html and "단가" not in html
    assert "자동 출력" in win.status_message

    # 보고서 검색에도 바로 반영
    win.date_from.setDate(win.date_to.date().addDays(-7))
    win._on_report_search(silent=True)
    assert win.report_table.rowCount() == 1
    assert "완료 1건" in win.summary_label.text()
    assert "실중량 합계 9,000 kg" in win.summary_label.text()
    assert "금액" not in win.summary_label.text()

    # ---- 같은 차량으로 1차를 또 누르면 "2차로 전환할까요?" -------------------
    rid2 = db.save_first_weighing(
        "11가1111", 5000, customer="군산골재", item="모래", unit="kg", when=None,
    )
    win.loss_kg_edit.setText("0")
    win._set_mode("first")
    win.vehicle_edit.setText("11가1111")
    win.customer_edit.setText("군산골재")
    win.item_edit.setText("모래")
    _stable_at(app, win, 2000)
    win._on_measure()
    assert spy.last("question")[1] == "미출차 기록 있음"
    assert win.mode == "second" and win._selected_waiting_id == rid2
    assert db.get(rid2)["status"] == "WAITING"
    assert win.done_table.rowCount() == 1
    QTest.keyClick(win, Qt.Key.Key_F8)
    pump(app, timeout=0.1)
    rec2 = db.get(rid2)
    assert rec2["status"] == "DONE" and rec2["net_weight"] == 3000.0
    assert win.done_table.rowCount() == 2
    assert len(printed) == 2


# =========================================================================== #
# 4. 표 클릭 · 수정 · 1차삭제 · 2차->1차 · 전표(P) · 배차선택 · 차량등록
# =========================================================================== #
def test_tables_edit_revert_delete_and_print(gui, monkeypatch):
    app, win, db, spy = gui
    previews = []
    monkeypatch.setattr(
        exporter, "print_preview",
        lambda html, fmt="A4_3", parent=None: previews.append((fmt, html)),
    )
    now = datetime.now().replace(microsecond=0)
    r1 = db.save_first_weighing(
        "11가1111", 30000, customer="전주철강", item="고철", driver="이기사",
        company_affil="전주운수", manager="박담당", passengers=1,
        unit="kg", when=now - timedelta(minutes=55),
    )
    db.complete_second_weighing(r1, 5200, when=now - timedelta(minutes=40))
    r2 = db.save_first_weighing(
        "64바5555", 12400, customer="익산산업", item="알루미늄", driver="최기사",
        company_affil="익산운수", manager="김담당", passengers=2,
        unit="kg", when=now - timedelta(minutes=35),
    )
    db.complete_second_weighing(r2, 3900, loss_pct=5, when=now - timedelta(minutes=20))
    w1 = db.save_first_weighing(
        "82가1234", 25000, customer="한국철강", item="고철", driver="김기사",
        company_affil="한국철강", manager="김담당", passengers=1,
        unit="kg", when=now - timedelta(minutes=15),
    )
    w2 = db.save_first_weighing(
        "77다3333", 18500, customer="군산골재", item="모래", driver="박기사",
        company_affil="군산골재", manager="박담당", passengers=2, direction="출고",
        unit="kg", when=now - timedelta(minutes=5),
    )
    win.refresh_waiting()
    win.refresh_done()
    win._on_report_search(silent=True)
    pump(app, timeout=0.1)

    # ---- 「1차 계량」 표: 최신 1차가 위, 5칸 ---------------------------------
    assert win.waiting_table.rowCount() == 2
    assert [win.waiting_table.item(0, c).text() for c in (2, 3, 4)] == ["77다3333", "18,500", "2"]
    assert [win.waiting_table.item(1, c).text() for c in (2, 3, 4)] == ["82가1234", "25,000", "1"]
    assert re.match(r"^\d{4}-\d{2}-\d{2}$", win.waiting_table.item(0, 0).text())
    assert re.match(r"^\d{2}:\d{2}:\d{2}$", win.waiting_table.item(0, 1).text())

    # ---- 「계량 완료」 표: 최신 완료가 위, 6칸 -------------------------------
    assert win.done_table.rowCount() == 2
    assert win.done_table.item(0, 2).text() == "64바5555"
    assert win.done_table.item(0, 3).text() == "12,400"
    assert win.done_table.item(0, 4).text() == "3,900"
    assert win.done_table.item(0, 5).text() == "8,075"      # 8,500 - 5% = 8,075
    assert win.done_table.item(1, 2).text() == "11가1111"
    assert win.done_table.item(1, 5).text() == "24,800"

    # ---- 1차 대기 행 클릭 → 폼 로드 + 2차 대기 -------------------------------
    win._on_waiting_clicked(1, 0)
    pump(app, timeout=0.05)
    assert win.vehicle_edit.text() == "82가1234"
    assert win.company_edit.text() == "한국철강"
    assert win.customer_edit.text() == "한국철강"
    assert win.item_edit.text() == "고철"
    assert win.first_weight_edit.text() == "25,000"
    assert win.mode == "second"
    assert win._find_target_waiting()["id"] == w1
    # 선택 행 머리글에 ▶ 표시
    assert win.waiting_table.verticalHeaderItem(1).text() == "▶"
    assert win.waiting_table.verticalHeaderItem(0).text() == ""

    # ---- 완료 행 클릭 → 확정값이 폼·중량판에 표시 -----------------------------
    win.done_table.selectRow(0)
    win._on_done_clicked(0, 0)
    pump(app, timeout=0.05)
    assert win._current_record["id"] == r2
    assert win._selected_waiting_id is None
    assert win.first_weight_edit.text() == "12,400"
    assert win.second_weight_edit.text() == "3,900"
    assert win.loss_kg_edit.text() == "425"       # 8,500 x 5% = 425 kg
    assert win.net_value_edit.text() == "8,075"
    assert win.vehicle_edit.text() == "64바5555"

    # ---- 차량정보 수정 (감량 kg 변경) ---------------------------------------
    updated = win._apply_edit_done(r2, {
        "vehicle_no": "64바5555", "company_affil": "익산운수", "customer": "익산산업",
        "item": "알루미늄", "driver": "최기사", "manager": "김담당",
        "passengers": 3, "direction": "출고", "note": "수정함",
        "loss_kg": 850.0, "first_weight": 12400.0, "second_weight": 3900.0,
    })
    assert updated["note"] == "수정함" and updated["passengers"] == 3
    assert updated["direction"] == "출고" and updated["loss_kg"] == 850.0
    assert updated["loss_weight"] == 850.0 and updated["loss_pct"] == 10.0
    assert updated["net_weight"] == 7650.0
    assert win.done_table.item(0, 5).text() == "7,650"
    assert win.note_edit.toPlainText() == "수정함"
    assert win.passengers_edit.text() == "3"

    # ---- _EditDialog 자체 검증 ----------------------------------------------
    rec_r2 = db.get(r2)
    dlg = _EditDialog(rec_r2, win)
    vals = dlg.values()
    assert vals["loss_kg"] == 850.0 and vals["passengers"] == 3
    assert "unit_price" not in vals              # show_price OFF → 단가 칸 없음
    dlg.w1.setText("abc")
    assert dlg.values() is None
    dlg_price = _EditDialog(rec_r2, win, show_price=True)
    dlg_price.unit_price.setText("50")
    assert dlg_price.values()["unit_price"] == 50.0
    dlg_price.deleteLater()
    dlg.deleteLater()
    rec_w1 = db.get(w1)
    dlg_w = _EditDialog(rec_w1, win)
    vals_w = dlg_w.values()
    assert "second_weight" not in vals_w and vals_w["vehicle_no"] == "82가1234"
    dlg_w.deleteLater()

    # ---- [1차삭제]: 1차 대기 행 선택 후 삭제 --------------------------------
    win.waiting_table.selectRow(0)               # 77다3333
    win._on_delete_first()
    assert spy.last("question")[1] == "1차삭제"
    assert db.get(w2) is None
    assert win.waiting_table.rowCount() == 1
    win.waiting_table.clearSelection()
    win._on_delete_first()
    assert spy.last("information")[1] == "1차삭제"

    # ---- [2차->1차]: 완료 행 선택 후 1차 대기로 되돌리기 --------------------
    win.done_table.selectRow(0)                 # 64바5555 (r2)
    win._on_revert_to_first()
    assert spy.last("question")[1] == "2차->1차"
    back = db.get(r2)
    assert back["status"] == "WAITING" and back["second_weight"] is None
    assert back["net_weight"] is None and back["single_shot"] == 0
    assert win.done_table.rowCount() == 1
    assert win.waiting_table.rowCount() == 2
    assert win.mode == "second" and win._current_record["id"] == r2
    assert win.vehicle_edit.text() == "64바5555"
    win.done_table.clearSelection()
    win._on_revert_to_first()
    assert spy.last("information")[1] == "2차->1차"

    # ---- 전표(P): 선택 기록 미리보기 (기본 A4 3연식) --------------------------
    win._clear_form()
    win._on_print_ticket()
    assert spy.last("information")[1] == "전표 출력"
    win.done_table.selectRow(0)                 # 11가1111 (r1)
    win._on_done_clicked(0, 0)
    pump(app, timeout=0.05)
    win.slip_btn.click()
    pump(app, timeout=0.05)
    assert len(previews) == 1 and previews[0][0] == "A4_3"
    assert "[공급자]" in previews[0][1] and "11가1111" in previews[0][1]

    # P 키: 텍스트 입력 칸이 아닐 때(표에 포커스) 전표 미리보기
    win.done_table.setFocus()
    pump(app, timeout=0.02)
    assert QApplication.focusWidget() is win.done_table
    win.keyPressEvent(QKeyEvent(QEvent.Type.KeyPress, Qt.Key.Key_P, Qt.KeyboardModifier.NoModifier))
    assert len(previews) == 2
    # P 키를 입력 중인 차량번호 칸에 치면 전표가 뜨지 않는다
    win.vehicle_edit.setFocus()
    pump(app, timeout=0.02)
    assert QApplication.focusWidget() is win.vehicle_edit
    win.keyPressEvent(QKeyEvent(QEvent.Type.KeyPress, Qt.Key.Key_P, Qt.KeyboardModifier.NoModifier))
    assert len(previews) == 2

    # ---- F8 키 이벤트 → _on_measure 연결 ------------------------------------
    QTest.keyClick(win, Qt.Key.Key_F5)
    pump(app, timeout=0.05)
    assert win.mode == "first" and win.vehicle_edit.text() == ""
    n_before = len(spy.calls)
    win.keyPressEvent(QKeyEvent(QEvent.Type.KeyPress, Qt.Key.Key_F8, Qt.KeyboardModifier.NoModifier))
    assert len(spy.calls) == n_before + 1 and spy.last("warning")[1] == "차량번호"

    # ---- 배차선택 대화상자: 등록 차량 / 1차 대기 목록 ------------------------
    db.save_vehicle(
        "82가1234", company_affil="한국철강", customer="한국철강", item="고철",
        driver="김기사", manager="김담당", tare_weight=25000, passengers=1, direction="입고",
    )
    db.save_vehicle(
        "99하9999", company_affil="새운수", customer="새거래처", item="비철",
        driver="새기사", manager="이담당", tare_weight=9000, passengers=2, direction="출고",
    )
    dd = _DispatchDialog(db, win)
    assert dd.vehicle_table.rowCount() == 2
    assert dd.waiting_table.rowCount() == 2
    dd.filter_edit.setText("99하")
    assert dd.vehicle_table.rowCount() == 1 and dd.waiting_table.rowCount() == 0
    dd.filter_edit.setText("")
    dd._on_vehicle_double(0, 0)                  # 82가1234 (등록 차량, 1차 대기 있음)
    assert dd.result_kind == "vehicle" and dd.result_value["plate"] == "82가1234"
    dd.deleteLater()
    win._apply_vehicle_record({"plate": "82가1234", "company_affil": "한국철강",
                               "customer": "한국철강", "item": "고철", "driver": "김기사",
                               "manager": "김담당", "tare_weight": 25000.0,
                               "passengers": 1, "direction": "입고"})
    assert win.mode == "second"
    assert win.vehicle_edit.text() == "82가1234"
    assert win.first_weight_edit.text() == "25,000"
    # 대기 없는 등록 차량 → 폼 채우고 1차 대기
    win._apply_vehicle_record({"plate": "99하9999", "company_affil": "새운수",
                               "customer": "새거래처", "item": "비철", "driver": "새기사",
                               "manager": "이담당", "tare_weight": 9000.0,
                               "passengers": 2, "direction": "출고"})
    assert win.mode == "first"
    assert win.vehicle_edit.text() == "99하9999"
    assert win.company_edit.text() == "새운수" and win.customer_edit.text() == "새거래처"
    assert win.direction_combo.currentText() == "출고"

    # ---- 차량등록 대화상자: 저장 · 검색 · 삭제 --------------------------------
    vd = _VehicleDialog(db, win)
    assert vd.table.rowCount() == 2
    vd.plate_edit.setText("12가3456")
    vd.company_edit.setText("전주운수")
    vd.customer_edit.setText("전주철강")
    vd.item_edit.setText("고철")
    vd.driver_edit.setText("홍기사")
    vd.manager_edit.setText("홍담당")
    vd.tare_edit.setText("12,000")
    vd.passengers_edit.setText("2")
    vd.direction_combo.setCurrentText("출고")
    vd._on_save()
    saved = db.get_vehicle("12가3456")
    assert saved["tare_weight"] == 12000.0 and saved["passengers"] == 2
    assert saved["direction"] == "출고" and saved["company_affil"] == "전주운수"
    assert vd.table.rowCount() == 3
    vd.search_edit.setText("전주운수")
    assert vd.table.rowCount() == 1
    vd.search_edit.setText("")
    assert vd.table.rowCount() == 3
    vd.table.selectRow(0)
    vd._on_row_clicked(0, 0)
    assert vd.plate_edit.text() == "12가3456"
    spy.question_answer = QMessageBox.StandardButton.Yes
    vd._on_delete()
    assert db.get_vehicle("12가3456") is None
    assert vd.table.rowCount() == 2
    vd.deleteLater()


# =========================================================================== #
# 5. 1회(F7) 계량 · 수동 입력(1차/2차 · 두 중량) · 자동 출력 ON/OFF
# =========================================================================== #
def test_single_and_manual_flow(gui, monkeypatch):
    app, win, db, spy = gui
    printed = []

    def fake_print(html, fmt="A4_3", parent=None):
        printed.append(fmt)
        return True

    monkeypatch.setattr(exporter, "print_html_silent", fake_print)

    # ---- 1회(F7) + 수동: 한 번 잰 중량 + 감량(kg) ---------------------------
    win.manual_btn.setChecked(True)
    pump(app, timeout=0.05)
    QTest.keyClick(win, Qt.Key.Key_F7)
    pump(app, timeout=0.05)
    assert win.mode == "single"
    win._on_measure()                            # 빈 분홍 칸 → 경고
    assert spy.last("warning")[1] == "차량번호"

    _fill_pink(win, "44라4444", "군산골재", "모래", "군산골재")
    win.first_weight_edit.setText("8,000")
    win.second_weight_edit.setText("")
    win.loss_kg_edit.setText("400")
    pump(app, timeout=0.05)
    assert win.net_value_edit.text() == "7,600"
    win.measure_btn.click()
    pump(app, timeout=0.1)

    single = db.search_done(vehicle_no="44라4444")[0]
    assert single["single_shot"] == 1 and single["first_weight"] == 8000.0
    assert single["second_weight"] == 0.0 and single["net_weight"] == 7600.0
    assert single["loss_kg"] == 400.0 and single["loss_weight"] == 400.0
    assert single["loss_pct"] == 5.0
    assert win.done_table.rowCount() == 1
    row0 = [win.done_table.item(0, c).text() for c in range(6)]
    assert row0[2] == "44라4444" and row0[3] == "8,000"
    assert row0[4] == "1회" and row0[5] == "7,600"
    assert win.mode == "first"
    assert printed == ["A4_3"]
    assert "자동 출력" in win.status_message

    # ---- 1회 + 수동: 두 중량(1차 12,000 / 2차 2,000) → 실중량 10,000 ---------
    win.cancel_btn.click()
    QTest.keyClick(win, Qt.Key.Key_F7)
    pump(app, timeout=0.05)
    _fill_pink(win, "33가3333", "전주철강", "고철", "전주철강")
    win.first_weight_edit.setText("12,000")
    win.second_weight_edit.setText("2,000")
    win.loss_kg_edit.setText("0")
    pump(app, timeout=0.05)
    assert win.net_value_edit.text() == "10,000"
    win.measure_btn.click()
    pump(app, timeout=0.1)
    rec = db.search_done(vehicle_no="33가3333")[0]
    assert rec["status"] == "DONE" and rec["single_shot"] == 0
    assert rec["first_weight"] == 12000.0 and rec["second_weight"] == 2000.0
    assert rec["net_weight"] == 10000.0 and rec["amount"] == 0
    assert len(printed) == 2

    # ---- 잘못된 수동 중량 → 경고 -------------------------------------------
    win.cancel_btn.click()
    QTest.keyClick(win, Qt.Key.Key_F7)
    pump(app, timeout=0.05)
    _fill_pink(win, "66다6666", "군산골재", "모래", "군산골재")
    win.first_weight_edit.setText("abc")
    win.measure_btn.click()
    pump(app, timeout=0.05)
    assert spy.last("warning")[1] == "1차 중량"
    assert len(db.search_done(vehicle_no="66다6666")) == 0

    # ---- 수동 1차 → 대기 등록, 수동 2차 → 완료 -------------------------------
    QTest.keyClick(win, Qt.Key.Key_F5)
    pump(app, timeout=0.05)
    assert win.mode == "first"
    _fill_pink(win, "55나2222", "한국철강", "비철", "한국철강")
    win.first_weight_edit.setText("20,000")
    win.loss_kg_edit.setText("0")
    pump(app, timeout=0.05)
    win.measure_btn.click()
    pump(app, timeout=0.1)
    assert db.count_waiting() == 1
    assert win.mode == "second"
    assert win.first_weight_edit.text() == "20,000"
    win.second_weight_edit.setText("5,000")
    pump(app, timeout=0.05)
    assert win.net_value_edit.text() == "15,000"
    win.measure_btn.click()
    pump(app, timeout=0.1)
    done2 = db.search_done(vehicle_no="55나2222")[0]
    assert done2["net_weight"] == 15000.0 and done2["status"] == "DONE"
    assert len(printed) == 3

    # ---- 수동 OFF → 읽기전용 ------------------------------------------------
    win.manual_btn.setChecked(False)
    pump(app, timeout=0.05)
    assert win.first_weight_edit.isReadOnly() is True
    assert win.second_weight_edit.isReadOnly() is True

    # ---- auto_print OFF → 완료해도 자동 출력 안 함 ---------------------------
    db.set_setting("auto_print", "0")
    win._apply_settings_flags()
    assert win.auto_print is False
    win.manual_btn.setChecked(True)
    QTest.keyClick(win, Qt.Key.Key_F7)
    pump(app, timeout=0.05)
    _fill_pink(win, "88사8888", "군산골재", "모래", "군산골재")
    win.first_weight_edit.setText("5,000")
    win.second_weight_edit.setText("")
    win.loss_kg_edit.setText("0")
    pump(app, timeout=0.05)
    win.measure_btn.click()
    pump(app, timeout=0.1)
    assert len(printed) == 3
    assert "자동 출력" not in win.status_message
    assert db.search_done(vehicle_no="88사8888")


# =========================================================================== #
# 6. show_price 토글 — 폼·표·환경설정·계량증명서·엑셀
# =========================================================================== #
def test_show_price_toggle_hides_and_shows_price_ui(gui, tmp_path):
    app, win, db, spy = gui
    from openpyxl import load_workbook

    assert win.show_price is False
    assert all(not w.isVisible() for w in win.price_widgets)

    rid = db.save_manual_weighing(
        "82가1234", 12000, 2000, customer="한국철강", item="고철", loss_pct=5,
        unit_price=100,
    )
    assert db.get(rid)["amount"] == 950000
    win.refresh_waiting()
    win.refresh_done()
    win._on_report_search(silent=True)
    pump(app, timeout=0.05)

    assert win.done_table.columnCount() == 6
    assert win.report_table.columnCount() == 6
    row_texts = [win.done_table.item(0, c).text() for c in range(6)]
    assert "950,000" not in row_texts and "100" not in row_texts
    assert "금액" not in win.summary_label.text()

    # ---- 환경설정 대화상자에서 단가·금액 표시 ON ---------------------------------
    win.open_settings_dialog()
    pump(app, timeout=0.05)
    assert win.settings_dialog.isVisible()
    assert win.set_show_price.isChecked() is False
    win.set_show_price.setChecked(True)
    win._on_save_settings()
    pump(app, timeout=0.05)
    assert db.get_setting("show_price") == "1"
    assert win.show_price is True
    assert win.unit_price_label.isVisible() and win.unit_price_edit.isVisible()
    assert win.amount_title_label.isVisible() and win.amount_label.isVisible()
    price_labels = [lb for lb in win.findChildren(QLabel) if lb.text() in ("단 가", "금 액")]
    assert len(price_labels) == 2 and all(lb.isVisible() for lb in price_labels)

    # 표 열: 단가·금액 2열 추가 (8칸)
    assert win.done_table.columnCount() == 8
    assert win.report_table.columnCount() == 8
    assert [win.done_table.horizontalHeaderItem(i).text() for i in range(8)] == DONE_HEADERS + PRICE_HEADERS
    assert [win.report_table.horizontalHeaderItem(i).text() for i in range(8)] == DONE_HEADERS + PRICE_HEADERS
    assert PRICE_HEADERS == ["단가", "금액"]
    assert win.done_table.item(0, 6).text() == "100"
    assert win.done_table.item(0, 7).text() == "950,000"
    assert win.report_table.item(0, 6).text() == "100"
    assert win.report_table.item(0, 7).text() == "950,000"
    assert "금액 합계 950,000 원" in win.summary_label.text()
    win.settings_dialog.close()

    # ---- 메인 폼: 단가 입력 → 금액 미리보기 ------------------------------------
    win.manual_btn.setChecked(True)
    pump(app, timeout=0.05)
    QTest.keyClick(win, Qt.Key.Key_F7)
    pump(app, timeout=0.05)
    _fill_pink(win, "77다3333", "익산산업", "고철", "익산산업")
    win.first_weight_edit.setText("12000")
    win.second_weight_edit.setText("2000")
    win.loss_kg_edit.setText("500")
    win.unit_price_edit.setText("100")
    pump(app, timeout=0.05)
    assert win.net_value_edit.text() == "9,500"
    assert win.amount_label.text() == "950,000"

    win.measure_btn.click()
    pump(app, timeout=0.1)
    rec = db.search_done(vehicle_no="77다3333")[0]
    assert rec["unit_price"] == 100.0 and rec["amount"] == 950000
    assert win.done_table.rowCount() == 2
    row0 = [win.done_table.item(0, c).text() for c in range(8)]
    assert row0[2] == "77다3333" and row0[6] == "100" and row0[7] == "950,000"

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

    # ---- 다시 OFF: UI·열·문서에서 모두 사라진다 ---------------------------------
    win.open_settings_dialog()
    pump(app, timeout=0.05)
    win.set_show_price.setChecked(False)
    win._on_save_settings()
    pump(app, timeout=0.05)
    assert db.get_setting("show_price") == "0" and win.show_price is False
    assert all(not w.isVisible() for w in win.price_widgets)
    assert win.done_table.columnCount() == 6
    assert win.report_table.columnCount() == 6
    assert [win.done_table.horizontalHeaderItem(i).text() for i in range(6)] == DONE_HEADERS
    assert "금액" not in win.summary_label.text()
    html_off, _ = win._build_ticket(rec)
    assert ">단 가<" not in html_off and "950,000" not in html_off
    win.settings_dialog.close()


# =========================================================================== #
# 7. 보고서/기간조회/엑셀 대화상자 · 인쇄 양식 · 환경설정 저장 · 메뉴 동작
# =========================================================================== #
def test_report_dialog_print_formats_and_settings(gui, tmp_path, monkeypatch):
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

    # ---- 계량 현황 → 보고서 / 기간조회 / 엑셀 --------------------------------
    win.act_report.trigger()
    pump(app, timeout=0.1)
    assert win.report_dialog.isVisible()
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
    assert win.report_table.item(0, 3).text() == "25,000"
    assert win.report_table.item(0, 4).text() == "9,500"
    assert win.report_table.item(0, 5).text() == "13,950"
    win.flt_vehicle.setText("없는차량")
    win._on_report_search()
    assert win.report_table.rowCount() == 0
    assert "검색 결과가 없습니다" in win.summary_label.text()
    win.flt_vehicle.setText("")
    win.today_btn.click()
    assert win.report_table.rowCount() == 2
    win.month_btn.click()
    assert win.report_table.rowCount() == 2

    # 보고서 표 클릭 → 폼 로드 + 현재 기록
    win.report_table.selectRow(1)
    win._on_report_clicked(1, 0)
    assert win._current_record is not None
    assert win.vehicle_edit.text() == "82가1234"

    # ---- 계량증명서 양식: 기본 A4 3연식(가로) ---------------------------------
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

    # 목록 HTML (show_price OFF -> 단가·금액 없음, 엑셀/목록 양식은 기존 10칸)
    html_list = build_list_html(win._search_results, db.get_settings())
    assert "금액" not in html_list and "단가" not in html_list
    assert html_list.count("<th>") == 10

    # 계량 현황 → 계근표 미리보기 / PDF (선택 기록 r1)
    win._current_record = db.get(r1)
    win.act_slip_preview.trigger()
    pump(app, timeout=0.05)
    assert previews == ["A4_3"]

    # ---- 엑셀 내보내기 (show_price OFF -> 12열) --------------------------------
    xlsx = tmp_path / "out.xlsx"
    exporter.export_excel(win._search_results, str(xlsx), db.get_settings())
    assert xlsx.exists() and xlsx.stat().st_size > 3000

    # ---- 환경설정 저장 ---------------------------------------------------------
    win.open_settings_dialog()
    pump(app, timeout=0.1)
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
    assert win.windowTitle() == "계량 관리 V8.0"        # 창 제목은 사진 그대로
    win.settings_dialog.close()
    win.report_dialog.close()

    # ---- 메뉴: 기초자료 → 차량등록... (모달 대화상자를 exec 대신 가로채 확인) ----
    opened = []
    monkeypatch.setattr(_VehicleDialog, "exec", lambda self: opened.append(self) or 0)
    win.act_vehicle.trigger()
    assert len(opened) == 1


# =========================================================================== #
# 8. 불안정(US) 계량 허용 설정(allow_unstable) — 기본 ON / 끄면 ST만
# =========================================================================== #
def _us_at(app, win, kg, timeout=4.0):
    win._sim.set_target(kg, duration=0.1)
    win._sim.set_status("US")
    ok = pump(
        app,
        lambda: win._last_frame is not None
        and win._last_frame.status == "US"
        and float(win._last_frame.weight) == float(kg),
        timeout=timeout,
    )
    assert ok, f"{kg} kg 불안정(US) 실패: {win._last_frame.summary() if win._last_frame else None}"
    pump(app, timeout=0.05)


def test_allow_unstable_setting_controls_us_weighing(gui, monkeypatch):
    app, win, db, spy = gui
    monkeypatch.setattr(exporter, "print_html_silent", lambda html, fmt="A4_3", parent=None: True)

    # 기본값: 허용 ON (DB · 창 플래그 · 환경설정 체크박스 모두)
    assert db.get_setting("allow_unstable") == "1"
    assert win.allow_unstable is True
    assert win.set_allow_unstable.isChecked() is True

    # 시뮬레이터 시작 → 15,000 kg 불안정(US)
    win.comm.sim_btn.setChecked(True)
    assert pump(app, lambda: win._last_frame is not None)
    _us_at(app, win, 15000)

    # ---- 1차: US 상태인데도 저장되고 '불안정 중량으로 저장됨' 안내 ----------
    QTest.keyClick(win, Qt.Key.Key_F5)
    pump(app, timeout=0.05)
    _fill_pink(win, "82가1234", "한국철강", "고철", "한국철강")
    win._on_measure()
    pump(app, timeout=0.1)
    assert db.count_waiting() == 1
    assert db.get_waiting()[0]["first_weight"] == 15000.0
    assert "불안정 중량으로 저장됨" in win.status_message
    assert all(c[1] != "중량 불안정 (US)" for c in spy.calls)
    assert win.mode == "second"

    # ---- 2차: US 상태에서 출차 중량을 그대로 완료 ---------------------------
    _us_at(app, win, 5000)
    win._on_measure()
    pump(app, timeout=0.1)
    done = db.search_done(vehicle_no="82가1234")
    assert len(done) == 1 and done[0]["net_weight"] == 10000.0
    assert "불안정 중량으로 저장됨" in win.status_message

    # ---- 1회(F7): US 상태에서 한 번 잰 중량으로 완료 -------------------------
    QTest.keyClick(win, Qt.Key.Key_F7)
    pump(app, timeout=0.05)
    _us_at(app, win, 8000)
    _fill_pink(win, "77다3333", "익산산업", "모래", "익산산업")
    win._on_measure()
    pump(app, timeout=0.1)
    single = db.search_done(vehicle_no="77다3333")
    assert len(single) == 1 and single[0]["single_shot"] == 1
    assert single[0]["net_weight"] == 8000.0
    assert "불안정 중량으로 저장됨" in win.status_message

    # ---- 환경설정에서 허용 OFF → US 상태는 막힌다 ---------------------------
    win.open_settings_dialog()
    pump(app, timeout=0.05)
    assert win.set_allow_unstable.isChecked() is True
    win.set_allow_unstable.setChecked(False)
    win._on_save_settings()
    pump(app, timeout=0.05)
    assert db.get_setting("allow_unstable") == "0"
    assert win.allow_unstable is False
    win.settings_dialog.close()

    # 1회(F7) US → 경고 + 저장 안 됨
    QTest.keyClick(win, Qt.Key.Key_F7)
    pump(app, timeout=0.05)
    _us_at(app, win, 8000)
    _fill_pink(win, "88사8888", "군산골재", "모래", "군산골재")
    n_calls = len(spy.calls)
    win._on_measure()
    pump(app, timeout=0.05)
    assert len(spy.calls) == n_calls + 1 and spy.last("warning")[1] == "중량 불안정 (US)"
    assert db.search_done(vehicle_no="88사8888") == []

    # 1차(F5) US → 경고 + 저장 안 됨
    QTest.keyClick(win, Qt.Key.Key_F5)
    pump(app, timeout=0.05)
    _fill_pink(win, "66다6666", "군산골재", "모래", "군산골재")
    win._on_measure()
    pump(app, timeout=0.05)
    assert spy.last("warning")[1] == "중량 불안정 (US)"
    assert db.count_waiting() == 0

    # ---- 수동 입력은 허용 OFF · US 상태에서도 항상 된다 ---------------------
    win.manual_btn.setChecked(True)
    pump(app, timeout=0.05)
    QTest.keyClick(win, Qt.Key.Key_F7)
    pump(app, timeout=0.05)
    _fill_pink(win, "55나2222", "한국철강", "비철", "한국철강")
    win.first_weight_edit.setText("5,500")
    win.second_weight_edit.setText("")
    win.measure_btn.click()
    pump(app, timeout=0.1)
    manual = db.search_done(vehicle_no="55나2222")
    assert len(manual) == 1 and manual[0]["net_weight"] == 5500.0
    win.manual_btn.setChecked(False)
    pump(app, timeout=0.05)

    # ---- 다시 허용 ON 이어도 과부하(OL)는 막힌다 -----------------------------
    win.open_settings_dialog()
    pump(app, timeout=0.05)
    win.set_allow_unstable.setChecked(True)
    win._on_save_settings()
    pump(app, timeout=0.05)
    assert db.get_setting("allow_unstable") == "1"
    win.settings_dialog.close()

    win._sim.set_status("OL")
    assert pump(app, lambda: win._last_frame.status == "OL", timeout=3.0)
    pump(app, timeout=0.05)
    QTest.keyClick(win, Qt.Key.Key_F7)
    pump(app, timeout=0.05)
    _fill_pink(win, "99하9999", "군산골재", "모래", "군산골재")
    win._on_measure()
    pump(app, timeout=0.05)
    assert spy.last("warning")[1] == "과부하 (OL)"
    assert db.search_done(vehicle_no="99하9999") == []


# =========================================================================== #
# 9. 차량 번호 클릭 드롭다운 — 저장 차량번호 목록 · 자동 채움 · 설정 토글
# =========================================================================== #
def test_vehicle_popup_click_lists_saved_and_autofills(gui):
    app, win, db, spy = gui
    db.save_vehicle(
        "82가1234", company_affil="한국철강", customer="한국철강", item="고철",
        driver="김기사", manager="김담당", tare_weight=15000, passengers=2, direction="출고",
    )
    db.save_vehicle(
        "99하9999", company_affil="새운수", customer="새거래처", item="비철",
        driver="새기사", manager="이담당", tare_weight=9000, passengers=1, direction="입고",
    )
    db.save_vehicle("12가3456", company_affil="전주운수")   # 나머지 칸은 비어 있음
    now = datetime.now().replace(microsecond=0)
    r1 = db.save_first_weighing(
        "77다3333", 12000, company_affil="익산운수", customer="익산산업", item="모래",
        driver="이기사", manager="박담당", passengers=1, direction="입고",
        when=now - timedelta(hours=2),
    )
    db.complete_second_weighing(r1, 2000, when=now - timedelta(hours=1, minutes=50))
    win._refresh_completers()

    expected = ["12가3456", "82가1234", "99하9999", "77다3333"]
    assert db.saved_vehicle_numbers() == expected
    model = win.vehicle_completer.model()
    assert [model.index(i, 0).data() for i in range(model.rowCount())] == expected

    # 분홍색 차량 번호 칸 + 분홍 팝업 스타일
    from ui.style import STYLE
    assert win.vehicle_edit.objectName() == "pinkEdit"
    popup = win.vehicle_completer.popup()
    assert popup.objectName() == "vehiclePopup"
    assert "#f6dde2" in popup.styleSheet()
    assert "#f6dde2" in STYLE

    # 빈 칸을 클릭하면 저장 차량번호 전체 목록이 바로 펼쳐진다
    assert popup.isVisible() is False
    QTest.mouseClick(win.vehicle_edit, Qt.MouseButton.LeftButton)
    assert pump(app, lambda: popup.isVisible(), timeout=1.0), "차량 번호 클릭 시 드롭다운이 열리지 않음"
    rows = [popup.model().index(i, 0).data() for i in range(popup.model().rowCount())]
    assert rows == expected
    assert win.vehicle_edit.text() == ""

    # 포커스만 받아도(다른 칸에서 이동) 목록이 열린다
    win._hide_vehicle_popup()
    pump(app, timeout=0.05)
    assert popup.isVisible() is False
    win.item_edit.setFocus()
    pump(app, timeout=0.05)
    win.vehicle_edit.setFocus()
    assert pump(app, lambda: popup.isVisible(), timeout=1.0)

    # 글자를 치면 목록이 실시간으로 걸러진다
    win.item_edit.setFocus()
    pump(app, timeout=0.05)
    win._hide_vehicle_popup()
    win.vehicle_edit.clear()
    win.vehicle_edit.setFocus()
    assert pump(app, lambda: popup.isVisible(), timeout=1.0)
    QTest.keyClicks(win.vehicle_edit, "82")
    pump(app, timeout=0.1)
    assert win.vehicle_edit.text() == "82"
    assert win.vehicle_completer.completionCount() == 1
    assert popup.model().rowCount() == 1
    assert popup.model().index(0, 0).data() == "82가1234"

    # 목록에서 고르면(팝업 항목 클릭) 저장 정보가 자동으로 채워진다
    idx = popup.model().index(0, 0)
    rect = popup.visualRect(idx)
    QTest.mouseClick(popup.viewport(), Qt.MouseButton.LeftButton, pos=rect.center())
    pump(app, timeout=0.1)
    assert win.vehicle_edit.text() == "82가1234"
    assert win.company_edit.text() == "한국철강"
    assert win.customer_edit.text() == "한국철강"
    assert win.item_edit.text() == "고철"
    assert win.driver_edit.text() == "김기사"
    assert win.manager_combo.currentText() == "김담당"
    assert win.passengers_edit.text() == "2"
    assert win.direction_combo.currentText() == "출고"

    # 차량등록에 없는 번호는 같은 번호의 가장 최근 계량 기록에서 채운다
    win.note_edit.setPlainText("기존 메모")
    win.vehicle_completer.activated[str].emit("77다3333")
    pump(app, timeout=0.05)
    assert win.vehicle_edit.text() == "77다3333"
    assert win.company_edit.text() == "익산운수"
    assert win.customer_edit.text() == "익산산업"
    assert win.item_edit.text() == "모래"
    assert win.driver_edit.text() == "이기사"
    assert win.manager_combo.currentText() == "박담당"
    assert win.passengers_edit.text() == "1"
    assert win.direction_combo.currentText() == "입고"
    assert win.note_edit.toPlainText() == "기존 메모"     # 저장값 없는 칸은 그대로

    # 저장값이 빈 칸은 지우지 않는다
    win.customer_edit.setText("직접거래처")
    win.vehicle_completer.activated[str].emit("12가3456")
    pump(app, timeout=0.05)
    assert win.company_edit.text() == "전주운수"
    assert win.customer_edit.text() == "직접거래처"

    # 수동 입력이 켜져 있으면 공차중량도 1차 중량 칸에 들어간다
    win.manual_btn.setChecked(True)
    pump(app, timeout=0.05)
    win.vehicle_completer.activated[str].emit("99하9999")
    pump(app, timeout=0.05)
    assert win.first_weight_edit.text() == "9,000"
    win.manual_btn.setChecked(False)
    pump(app, timeout=0.05)

    # 환경설정에서 자동 표시를 끄면 클릭해도 열리지 않는다
    win.open_settings_dialog()
    pump(app, timeout=0.05)
    assert win.set_vehicle_popup.isChecked() is True
    win.set_vehicle_popup.setChecked(False)
    win._on_save_settings()
    pump(app, timeout=0.05)
    assert db.get_setting("vehicle_popup_enabled") == "0"
    assert win.vehicle_popup_enabled is False
    win.settings_dialog.close()
    win._hide_vehicle_popup()
    win.item_edit.setFocus()
    pump(app, timeout=0.05)
    QTest.mouseClick(win.vehicle_edit, Qt.MouseButton.LeftButton)
    pump(app, timeout=0.2)
    assert popup.isVisible() is False

    # 새로 저장한 차량번호도 다음 _refresh_completers 때 목록에 들어간다
    db.save_vehicle("66가6666", company_affil="완주산업")
    win._refresh_completers()
    model = win.vehicle_completer.model()
    assert [model.index(i, 0).data() for i in range(model.rowCount())] == [
        "12가3456", "66가6666", "82가1234", "99하9999", "77다3333",
    ]


if __name__ == "__main__":
    sys.exit(pytest.main([__file__, "-v"]))