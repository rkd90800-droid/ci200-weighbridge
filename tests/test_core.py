# -*- coding: utf-8 -*-
"""CI-200 계근 프로그램 핵심 로직 테스트 (proto / DB / 엑셀 / 계량표 HTML).

실행:  python3 -m pytest -q tests/test_core.py
       또는  python3 tests/test_core.py
"""

from __future__ import annotations

import os
import re
import sys
import time
from datetime import datetime, timedelta
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

import exporter  # noqa: E402
from ci200_protocol import (  # noqa: E402
    CI200Frame, FrameBuffer, FrameError, SerialReader, build_lamp, decode_lamp,
    encode_ci200_frame, parse_frame, parse_stream, try_parse_frame,
)
from database import (  # noqa: E402
    Database, calc_final_net, calc_loss_weight, calc_net_amount,
    calc_net_weight, convert_weight,
)
from simulator import Simulator  # noqa: E402

# 실제 CI-200A 가 보낸 원문 프레임 (Go 라이브러리 문서의 실장비 캡처, Device ID 00, 빈 계반)
REAL_FRAME = bytes([
    0x53, 0x54, 0x2C, 0x47, 0x53, 0x2C, 0x00, 0xC5, 0x2C,
    0x20, 0x20, 0x20, 0x20, 0x20, 0x30, 0x2E, 0x30,
    0x20, 0x6B, 0x67, 0x0D, 0x0A,
])


# =========================================================================== #
# 1. 프로토콜 파싱
# =========================================================================== #
def test_real_22byte_frame_parses_by_fixed_index():
    """정상 22바이트 프레임: ST,GS,<ID>,<LAMP>, + 8바이트 무게 + 공백 + 단위 + CR LF."""
    assert len(REAL_FRAME) == 22
    f = parse_frame(REAL_FRAME)
    assert f.status == "ST" and f.mode == "GS"
    assert f.device_id == 0x00
    assert f.lamp == 0xC5
    assert f.weight_text == "     0.0"
    assert str(f.weight) == "0.0"
    assert f.unit == "kg"
    assert f.is_stable and f.is_gross and not f.is_overload
    # Lamp 비트: bit7=1, bit6=Stable, bit5=0, bit2=Gross, bit0=Zero
    assert f.lamp_valid is True
    assert f.stable is True
    assert f.gross_lamp is True
    assert f.zero_lamp is True
    assert f.hold is False and f.printer is False and f.tare_lamp is False
    assert f.raw == REAL_FRAME


def test_parse_weight_12450_kg():
    f = parse_frame(encode_ci200_frame(12450, status="ST", mode="GS"))
    assert f.weight == 12450
    assert f.weight_text == "   12450"
    assert f.unit == "kg"
    assert f.formatted_weight(1) == "12,450.0"


def test_parse_unstable_and_overload_frames():
    f_us = parse_frame(encode_ci200_frame(3200.5, status="US", mode="GS"))
    assert f_us.is_unstable and not f_us.is_stable
    assert f_us.weight == 3200.5
    assert f_us.stable is False          # lamp 의 Stable 비트도 0

    f_ol = parse_frame(encode_ci200_frame("--------", status="OL", mode="GS"))
    assert f_ol.is_overload
    assert f_ol.weight is None           # 과부하 숫자는 무게가 아니다
    assert f_ol.is_stable is False

    f_nt = parse_frame(encode_ci200_frame(500, status="ST", mode="NT", tare=True))
    assert f_nt.mode == "NT" and f_nt.tare_lamp is True and f_nt.is_gross is False


def test_decode_lamp_and_build_lamp_roundtrip():
    lamp = build_lamp(stable=True, gross=True, zero=True)
    assert lamp == 0xC5
    d = decode_lamp(0xC5)
    assert d["valid"] and d["stable"] and d["gross_lamp"] and d["zero_lamp"]
    assert decode_lamp(0x00)["valid"] is False     # bit7=1, bit5=0 고정 위반
    # 직접 지정한 lamp 로 인코딩해도 그대로 나온다
    raw = encode_ci200_frame(100, lamp=0xFF)
    assert parse_frame(raw).lamp == 0xFF


@pytest.mark.parametrize("device_id", [0x2C, 0x0A, 0x0D, 0x00, 0x2A, 0x7F, 0x63])
def test_binary_device_id_comma_and_lf_do_not_break_parsing(device_id):
    """Device ID 가 0x2C(쉼표) 이거나 0x0A(LF) 여도 22바이트가 밀리지 않아야 한다."""
    raw = encode_ci200_frame(
        23450, status="ST", mode="GS", device_id=device_id, unit="kg",
    )
    assert len(raw) == 22
    assert raw[6] == device_id
    assert raw[20:22] == b"\r\n"
    # 원시 바이트 안에는 device_id 가 그대로 들어 있다
    if device_id == 0x2C:
        assert raw.count(b",") == 4        # 헤더 쉼표 3개 + Device ID 1개
        assert b"" in raw.split(b",")       # split(',') 로 가르면 빈 필드가 생기고 필드가 밀린다
    if device_id == 0x0A:
        assert b"\n" in raw[6:7]

    # CR LF 단위로 자른 FrameBuffer 를 통과시켜도 깨지지 않는다
    buf = FrameBuffer()
    out = buf.feed_parsed(raw)
    assert len(out) == 1
    f = out[0]
    assert f.device_id == device_id
    assert f.weight == 23450
    assert f.unit == "kg"
    assert f.status == "ST" and f.mode == "GS"
    assert buf.error_count == 0


def test_comma_device_id_followed_by_comma_and_lf_device_id_followed_by_lf():
    """가장 헷갈리는 연속 패턴: ID=0x2C 뒤에 0x2C(구분 쉼표), ID=0x0A 뒤에 값."""
    raw1 = encode_ci200_frame(1500, device_id=0x2C)
    assert raw1[6] == 0x2C and raw1[7] == 0xC4 and raw1[8] == 0x2C   # 0xC4 = 고정|Stable|Gross
    f1 = parse_stream(raw1)[0]
    assert f1.device_id == 0x2C and f1.lamp == 0xC4 and f1.weight == 1500

    raw2 = encode_ci200_frame(1500, device_id=0x0A)
    assert raw2[6] == 0x0A
    f2 = parse_stream(raw2)[0]
    assert f2.device_id == 0x0A and f2.weight == 1500


def test_frame_buffer_handles_fragmented_stream_byte_by_byte():
    frames = [
        encode_ci200_frame(25000, status="US", device_id=0x2C),
        encode_ci200_frame(25100.5, status="ST", device_id=0x0A),
        encode_ci200_frame("--------", status="OL", device_id=0x1C),
        encode_ci200_frame(0, status="ST", device_id=0x00),
    ]
    stream = b"".join(frames)

    buf = FrameBuffer()
    got: list[CI200Frame] = []
    for i in range(len(stream)):                 # 1바이트씩 쪼개서 투입
        got.extend(buf.feed_parsed(stream[i:i + 1]))
    assert len(got) == 4
    assert [g.status for g in got] == ["US", "ST", "OL", "ST"]
    assert [g.device_id for g in got] == [0x2C, 0x0A, 0x1C, 0x00]
    assert got[0].weight == 25000 and got[1].weight == 25100.5
    assert got[2].weight is None and got[3].weight == 0
    assert buf.error_count == 0

    # 랜덤 크기 조각(3, 7, 11바이트 등)으로도 같은 결과
    buf2 = FrameBuffer()
    got2 = []
    pos = 0
    for size in (3, 7, 11, 2, 5, 13, 4, 9, 6, 8, 1, 12, 10):
        while pos < len(stream) and size > 0:
            got2.extend(buf2.feed_parsed(stream[pos:pos + size]))
            pos += size
            break
    got2.extend(buf2.feed_parsed(stream[pos:]))
    assert [g.device_id for g in got2] == [0x2C, 0x0A, 0x1C, 0x00]


def test_frame_buffer_resyncs_after_garbage_and_broken_frame():
    good1 = encode_ci200_frame(1000, device_id=1)
    good2 = encode_ci200_frame(2000, device_id=2)
    # 쓰레기 + 깨진 프레임 조각 + 정상 2개
    broken = b"ST,GS,\x00\xc5,   12" + b"\r\n"      # 길이 부족(깨진 프레임)
    stream = b"junk-bytes\r\n" + good1 + broken + good2

    buf = FrameBuffer()
    got = buf.feed_parsed(stream)
    assert [g.weight for g in got] == [1000, 2000]
    assert [g.device_id for g in got] == [1, 2]
    assert buf.error_count >= 2


def test_frame_buffer_ignores_single_cr_or_lf_inside_device_id():
    """Device ID 0x0A(LF) 앞뒤가 CR 이 아니면 CR LF 쌍이 아니므로 자르지 않는다."""
    raw = encode_ci200_frame(777, device_id=0x0A)
    buf = FrameBuffer()
    assert buf.feed_parsed(raw[:1]) == []
    assert buf.feed_parsed(raw[1:6]) == []       # 여기까지 buf 에 0x0A 없음
    assert buf.feed_parsed(raw[6:7]) == []       # 0x0A 단독 투입 — 프레임 아님
    out = buf.feed_parsed(raw[7:])
    assert len(out) == 1 and out[0].device_id == 0x0A and out[0].weight == 777


def test_parse_frame_rejects_bad_frames():
    with pytest.raises(FrameError):
        parse_frame(b"XX,GS,\x00\xc5,   12450 kg\r\n")
    with pytest.raises(FrameError):
        parse_frame(b"ST,GS,\x00\xc5,   12450 kg\r\n"[:-2] + b"\r\n\r\n")  # 길이 초과
    assert try_parse_frame(b"garbage") is None
    # 단위가 없으면 거부
    with pytest.raises(FrameError):
        parse_frame(encode_ci200_frame(10)[:18] + b"  " + b"\r\n")


def test_21_byte_variant_without_space_before_unit_is_accepted():
    """문서 예시처럼 단위 앞 공백이 없는 21바이트 변형도 받아 준다."""
    body = b"ST,GS,\x00\xc5,   12450kg"          # 19 bytes + CRLF = 21
    assert len(body) == 19
    f = parse_frame(body + b"\r\n")
    assert f.weight == 12450 and f.unit == "kg"
    # strict=True 면 22바이트만 허용
    with pytest.raises(FrameError):
        parse_frame(body + b"\r\n", strict=True)


def test_parse_stream_multiple_frames_concatenated():
    stream = b"".join([
        encode_ci200_frame(0, device_id=0),
        encode_ci200_frame(1000.5, status="US", device_id=0),
        encode_ci200_frame(1000.5, status="ST", device_id=0),
        encode_ci200_frame(0, status="ST", device_id=0),
    ])
    out = parse_stream(stream)
    assert len(out) == 4
    assert [float(o.weight) for o in out] == [0.0, 1000.5, 1000.5, 0.0]
    assert [o.status for o in out] == ["ST", "US", "ST", "ST"]


def test_encode_validation():
    with pytest.raises(ValueError):
        encode_ci200_frame(1, status="ZZ")
    with pytest.raises(ValueError):
        encode_ci200_frame(1, mode="XX")
    with pytest.raises(ValueError):
        encode_ci200_frame(123456789)            # 8바이트 초과
    with pytest.raises(ValueError):
        encode_ci200_frame(1, device_id=300)
    with pytest.raises(ValueError):
        encode_ci200_frame(1, unit="kgs")


# =========================================================================== #
# 2. SerialReader (가짜 트랜스포트로 스레드/버퍼링 검증)
# =========================================================================== #
class _FakeSerial:
    """정해진 조각을 순서대로 돌려주고, 다 떨어지면 빈 바이트를 돌려주는 가짜 포트."""

    def __init__(self, chunks, label="fake"):
        self.chunks = list(chunks)
        self.label = label
        self.closed = False

    @property
    def in_waiting(self):
        return len(self.chunks[0]) if self.chunks else 0

    def read(self, n=1):
        if not self.chunks:
            time.sleep(0.005)
            return b""
        return self.chunks.pop(0)

    def close(self):
        self.closed = True


def test_serial_reader_receives_fragmented_frames_with_binary_device_ids():
    raw_a = encode_ci200_frame(18400, status="ST", device_id=0x2C)
    raw_b = encode_ci200_frame(900, status="ST", device_id=0x0A)
    stream = raw_a + raw_b
    chunks = [stream[i:i + 3] for i in range(0, len(stream), 3)]

    fake = _FakeSerial(chunks)
    frames: list[CI200Frame] = []
    statuses: list[tuple] = []
    reader = SerialReader(
        port="COM_TEST", baudrate=9600,
        on_frame=frames.append,
        on_status=lambda s, m: statuses.append((s, m)),
        transport_factory=lambda: fake,
        auto_reconnect=False,
        timeout=0.01,
    )
    reader.start()
    deadline = time.time() + 3.0
    while len(frames) < 2 and time.time() < deadline:
        time.sleep(0.01)
    reader.stop()

    assert len(frames) == 2, f"frames={frames}, statuses={statuses}"
    assert frames[0].device_id == 0x2C and frames[0].weight == 18400
    assert frames[1].device_id == 0x0A and frames[1].weight == 900
    assert any(s == "connected" for s, _ in statuses)
    assert fake.closed is True
    assert reader.reconnects == 0


def test_serial_reader_reports_error_and_reconnects():
    calls = {"n": 0}

    def factory():
        calls["n"] += 1
        if calls["n"] == 1:
            raise OSError("COM3 없음")
        return _FakeSerial([encode_ci200_frame(500, device_id=3)])

    frames: list[CI200Frame] = []
    statuses: list[str] = []
    reader = SerialReader(
        port="COM3", on_frame=frames.append,
        on_status=lambda s, m: statuses.append(s),
        transport_factory=factory,
        reconnect_delay=0.05, auto_reconnect=True, timeout=0.01,
    )
    reader.start()
    deadline = time.time() + 3.0
    while not frames and time.time() < deadline:
        time.sleep(0.01)
    reader.stop()
    assert len(frames) == 1 and frames[0].weight == 500
    assert "error" in statuses and "reconnecting" in statuses and "connected" in statuses
    assert reader.reconnects >= 1


# =========================================================================== #
# 3. 시뮬레이터
# =========================================================================== #
def test_simulator_truck_entry_settles_to_stable_target():
    frames: list[CI200Frame] = []
    sim = Simulator(on_frame=frames.append, rate_hz=100, truck_duration=0.25, jitter=0.0)
    sim.start()
    try:
        # 시작: 0 kg 안정
        deadline = time.time() + 2.0
        while not frames and time.time() < deadline:
            time.sleep(0.01)
        assert frames[0].weight == 0 and frames[0].status == "ST"
        assert frames[0].zero_lamp is True and frames[0].lamp_valid

        # 차량 진입: US(상승) -> ST(목표 25000 안정)
        sim.truck_enter(25000)
        deadline = time.time() + 3.0
        stable_hit = None
        while time.time() < deadline:
            if frames[-1].status == "ST" and frames[-1].weight == 25000:
                stable_hit = frames[-1]
                break
            time.sleep(0.01)
        assert stable_hit is not None, frames[-1].summary()
        seen_us = any(f.status == "US" for f in frames)
        assert seen_us, "차량 진입 중 불안정(US) 상태가 보여야 한다"
        weights = [float(f.weight) for f in frames if f.weight is not None]
        assert max(weights) == 25000.0

        # 과부하
        sim.set_status("OL")
        deadline = time.time() + 2.0
        while time.time() < deadline:
            if frames[-1].status == "OL":
                break
            time.sleep(0.01)
        assert frames[-1].status == "OL" and frames[-1].weight is None

        # 영점
        sim.set_status(None)
        sim.zero(duration=0.05)
        deadline = time.time() + 2.0
        while time.time() < deadline:
            last = frames[-1]
            if last.status == "ST" and last.weight == 0:
                break
            time.sleep(0.01)
        assert frames[-1].weight == 0 and frames[-1].status == "ST"
    finally:
        sim.stop()
    assert not sim.is_running
    assert sim.frames_sent >= 5


def test_simulator_with_comma_device_id_produces_parseable_frames():
    frames: list[CI200Frame] = []
    sim = Simulator(on_frame=frames.append, rate_hz=100, device_id=0x2C, jitter=0.0)
    sim.start()
    try:
        deadline = time.time() + 2.0
        while len(frames) < 3 and time.time() < deadline:
            time.sleep(0.01)
    finally:
        sim.stop()
    assert len(frames) >= 3
    assert all(f.device_id == 0x2C for f in frames)
    # 시뮬레이터가 만든 원시 프레임도 그대로 FrameBuffer 를 통과한다
    out = parse_stream(b"".join(f.raw for f in frames))
    assert len(out) == len(frames)
    assert all(f.device_id == 0x2C for f in out)


# =========================================================================== #
# 4. 데이터베이스: 1차 -> 2차 계량, 실중량/금액, 대기, 검색, 자동완성
# =========================================================================== #
@pytest.fixture()
def db(tmp_path):
    d = Database(str(tmp_path / "test_weighbridge.db"))
    yield d
    d.close()


def test_calc_net_amount_and_unit_conversion():
    # 실중량 = |1차 - 2차| (소수 3자리 반올림)
    assert calc_net_weight(25000, 9500) == 15500.0
    assert calc_net_weight(9500, 25000) == 15500.0
    assert calc_net_weight(100, 87.655) == 12.345
    # DB 호환용 내부 계산 (화면/인쇄에는 쓰지 않는다)
    net, amount = calc_net_amount(25000, 9500, 50, unit="kg", price_unit="kg")
    assert net == 15500.0
    assert amount == 775000
    # 순서가 반대여도 절대값
    assert calc_net_amount(9500, 25000, 50, "kg", "kg") == (15500.0, 775000)
    # kg 계량, 톤 단가
    net, amount = calc_net_amount(25000, 9500, 120000, unit="kg", price_unit="t")
    assert net == 15500.0 and amount == 1860000
    # 톤 계량, 톤 단가
    assert calc_net_amount(24.5, 9.2, 120000, unit="t", price_unit="t") == (15.3, 1836000)
    # 반올림: 12.345 kg * 1234.5원 -> 15,240원 (15,239.90..)
    net, amount = calc_net_amount(100, 87.655, 1234.5)
    assert net == 12.345 and amount == 15240
    # 단가 없이(0원) 2차를 완료해도 실중량은 그대로 계산된다
    assert calc_net_amount(25000, 9500, 0) == (15500.0, 0)
    assert convert_weight(1.5, "t", "kg") == 1500.0
    assert convert_weight(1500, "kg", "t") == 1.5
    assert convert_weight(123, "kg", "kg") == 123.0
    with pytest.raises(ValueError):
        convert_weight(1, "kg", "parsec")


def test_db_first_and_second_weighing_full_flow(db):
    t1 = datetime(2027, 1, 1, 8, 0, 0)
    t2 = datetime(2027, 1, 1, 9, 30, 0)
    rid = db.save_first_weighing(
        "82가1234", 25000.0, customer="한국철강", item="고철",
        driver="김기사", note="1번 창고", unit_price=50,
        unit="kg", price_unit="kg", when=t1,
    )
    rec = db.get(rid)
    assert rec["status"] == "WAITING"
    assert rec["weigh_no"] == "W-20270101-001"
    assert rec["first_time"] == "2027-01-01 08:00:00"
    assert rec["first_weight"] == 25000.0
    assert rec["second_weight"] is None and rec["net_weight"] is None and rec["amount"] is None
    assert rec["created_at"] == "2027-01-01 08:00:00"

    # 미출차 대기 목록 / 차량번호 조회
    waiting = db.get_waiting()
    assert [w["id"] for w in waiting] == [rid]
    assert db.count_waiting() == 1
    assert db.find_waiting_by_vehicle("82가1234")["id"] == rid
    assert db.find_waiting_by_vehicle("없는차량") is None

    # 같은 날 다음 계량번호
    assert db.next_weigh_no(t1) == "W-20270101-002"

    # 2차 계량 완료 -> 실중량 / 금액 자동 계산
    done = db.complete_second_weighing(rid, 9500.0, when=t2)
    assert done["status"] == "DONE"
    assert done["second_weight"] == 9500.0
    assert done["second_time"] == "2027-01-01 09:30:00"
    assert done["net_weight"] == 15500.0
    assert done["amount"] == 775000
    assert done["unit_price"] == 50
    assert done["note"] == "1번 창고"

    # 대기 목록에서 빠짐
    assert db.get_waiting() == []
    assert db.count_waiting() == 0
    assert db.find_waiting_by_vehicle("82가1234") is None

    # 이미 완료된 기록은 다시 완료할 수 없다
    with pytest.raises(ValueError):
        db.complete_second_weighing(rid, 9000)
    with pytest.raises(KeyError):
        db.complete_second_weighing(99999, 1)


def test_db_second_weighing_with_new_price_and_ton_price(db):
    t = datetime(2027, 1, 2, 10, 0, 0)
    rid = db.save_first_weighing(
        "전북88바9999", 24800, customer="군산골재", item="모래",
        unit_price=0, unit="kg", price_unit="t", when=t,
    )
    done = db.complete_second_weighing(
        rid, 11300, unit_price=120000, when=datetime(2027, 1, 2, 11, 0, 0),
    )
    # 13,500 kg = 13.5 t * 120,000원 = 1,620,000원
    assert done["net_weight"] == 13500.0
    assert done["amount"] == 1620000
    assert done["unit_price"] == 120000
    assert done["price_unit"] == "t"


def test_db_second_can_be_lighter_than_first_uses_abs(db):
    rid = db.save_first_weighing("11가1111", 8000, unit_price=10)
    done = db.complete_second_weighing(rid, 20000)
    assert done["net_weight"] == 12000.0 and done["amount"] == 120000


def test_db_search_filters_date_vehicle_customer_item(db):
    db.save_first_weighing("82가1234", 25000, customer="한국철강", item="고철",
                           unit_price=50, when=datetime(2027, 1, 1, 8, 0))
    db.complete_second_weighing(db.get_waiting()[0]["id"], 9500,
                                when=datetime(2027, 1, 1, 9, 0))

    r2 = db.save_first_weighing("55나2222", 12000, customer="군산골재", item="모래",
                                unit_price=30, when=datetime(2027, 1, 2, 8, 0))
    db.complete_second_weighing(r2, 2000, when=datetime(2027, 1, 2, 9, 0))

    r3 = db.save_first_weighing("82가1234", 30000, customer="한국철강", item="철스크랩",
                                unit_price=40, when=datetime(2027, 1, 3, 8, 0))
    db.complete_second_weighing(r3, 10000, when=datetime(2027, 1, 3, 9, 0))

    # 대기 1건 (1/3 에 새로 입차)
    r4 = db.save_first_weighing("77다3333", 5000, customer="대기거래처", item="기타",
                                unit_price=0, when=datetime(2027, 1, 3, 12, 0))

    assert len(db.search_done()) == 3                      # WAITING 제외
    assert len(db.search()) == 4
    assert [r["vehicle_no"] for r in db.search_done(date_from="2027-01-02", date_to="2027-01-02")] == ["55나2222"]
    assert len(db.search_done(date_from="2027-01-02", date_to="2027-01-03")) == 2
    assert len(db.search_done(vehicle_no="82가")) == 2
    assert len(db.search_done(customer="한국철강")) == 2
    assert [r["item"] for r in db.search_done(item="스크랩")] == ["철스크랩"]
    assert len(db.search_done(customer="한국", item="고철", date_from="2027-01-01", date_to="2027-01-31")) == 1
    assert len(db.search_done(customer="없는거래처")) == 0
    # 정렬: 최근(2차시각) 먼저
    assert [r["vehicle_no"] for r in db.search_done()] == ["82가1234", "55나2222", "82가1234"]
    # 상태 필터
    assert [r["id"] for r in db.search(status="WAITING")] == [r4]
    # 와일드카드 문자는 리터럴로 검색된다
    assert db.search_done(customer="%") == []

    totals = db.totals(db.search_done())
    assert totals["count"] == 3
    assert totals["net_weight"] == 15500.0 + 10000.0 + 20000.0
    assert totals["amount"] == 775000 + 300000 + 800000


def test_db_autocomplete_orders_by_frequency_and_distinct(db):
    for i in range(3):
        rid = db.save_first_weighing(f"82가{1000 + i}", 1000, customer="한국철강" if i < 2 else "군산골재",
                                     item="고철", driver="김기사")
    db.save_first_weighing("82가1000", 1000, customer="한국철강", item="모래", driver="이기사")
    assert db.autocomplete_customer()[0] == "한국철강"
    assert set(db.autocomplete_customer()) == {"한국철강", "군산골재"}
    assert len(db.autocomplete_customer()) == 2             # 중복 제거
    assert set(db.autocomplete_vehicle()) == {"82가1000", "82가1001", "82가1002"}
    assert db.autocomplete_vehicle()[0] == "82가1000"      # 2회 등장
    assert set(db.autocomplete_item()) == {"고철", "모래"}
    assert set(db.autocomplete_driver()) == {"김기사", "이기사"}


def test_db_update_record_recalculates_amount_and_settings_persist(tmp_path):
    path = str(tmp_path / "persist.db")
    db = Database(path)
    rid = db.save_first_weighing("99하9999", 5000, unit_price=10)
    db.complete_second_weighing(rid, 1000)
    rec = db.get(rid)
    assert rec["amount"] == 40000
    upd = db.update_record(rid, unit_price=25, note="단가 정정")
    assert upd["amount"] == 100000 and upd["note"] == "단가 정정"
    assert upd["weigh_no"] == rec["weigh_no"]

    # 설정 기본값과 저장
    st = db.get_settings()
    assert st["company_name"] == "전자저울 전북총판"
    assert st["business_no"] == "604-09-45608"
    assert st["print_format"] == "A4_3"        # 기본 양식: A4 가로 3연식
    assert st["show_price"] == "0"              # 단가·금액 기본 숨김
    assert st["auto_print"] == "1"
    assert st["unit"] == "kg" and st["baudrate"] == "9600"
    db.set_setting("print_format", "80mm")
    db.set_settings({"phone": "063-717-5033", "com_port": "COM3"})
    db.close()

    db2 = Database(path)
    assert db2.get_setting("print_format") == "80mm"
    assert db2.get_setting("com_port") == "COM3"
    assert db2.get(rid)["amount"] == 100000
    db2.close()


def test_db_delete_record(db):
    rid = db.save_first_weighing("33가3333", 1000)
    assert db.delete_record(rid) is True
    assert db.get(rid) is None
    assert db.delete_record(rid) is False


# =========================================================================== #
# 5. 엑셀 내보내기
# =========================================================================== #
def test_excel_export_creates_file_with_header_rows_and_totals(db, tmp_path):
    from openpyxl import load_workbook

    rid1 = db.save_first_weighing("82가1234", 25000, customer="한국철강", item="고철",
                                  driver="김기사", unit_price=50, note="1번 창고",
                                  when=datetime(2027, 1, 1, 8, 0))
    db.complete_second_weighing(rid1, 9500, when=datetime(2027, 1, 1, 9, 30))
    rid2 = db.save_first_weighing("55나2222", 12500, customer="군산골재", item="모래",
                                  driver="이기사", unit_price=25,
                                  when=datetime(2027, 1, 2, 8, 0))
    db.complete_second_weighing(rid2, 2500, when=datetime(2027, 1, 2, 9, 0))

    rows = db.search_done()
    out = tmp_path / "계량대장_test.xlsx"
    settings = db.get_settings()
    result = exporter.export_excel(rows, str(out), settings)
    assert result == str(out)
    assert out.exists() and out.stat().st_size > 3000

    wb = load_workbook(str(out))
    ws = wb.active
    assert ws.title == "계량대장"
    assert "전자저울 전북총판" in ws["A1"].value
    assert "차량 계량 대장" in ws["A1"].value
    assert "2건" in ws["A2"].value and "2027-01-01 ~ 2027-01-02" in ws["A2"].value

    headers = [ws.cell(row=4, column=c).value for c in range(1, 13)]
    assert headers == exporter.EXCEL_HEADERS
    assert "금액" not in headers and "단가" not in headers
    assert ws.max_column == 12
    assert ws.cell(row=4, column=1).font.bold is True

    # 데이터 행 2개
    data_rows = [5, 6]
    row5 = [ws.cell(row=5, column=c).value for c in range(1, 13)]
    row6 = [ws.cell(row=6, column=c).value for c in range(1, 13)]
    data = sorted([row5, row6], key=lambda r: r[0])
    assert data[0][0] == "W-20270101-001"
    assert data[0][1] == "한국철강" and data[0][2] == "82가1234" and data[0][3] == "고철"
    assert data[0][5] == 25000 and data[0][7] == 9500
    assert data[0][9] == 15500.0 and data[0][10] == "kg"
    assert data[0][11] == "1번 창고"
    assert data[1][0] == "W-20270102-001"
    assert data[1][9] == 10000.0 and data[1][10] == "kg"
    # 통합문서 어디에도 금액 값이 들어가지 않는다
    all_values = [v for row in (row5, row6) for v in row]
    assert 775000 not in all_values and 250000 not in all_values

    # 합계 행 (7행) — 건수와 실중량 합계만
    assert ws.cell(row=7, column=1).value == "합계 (2건)"
    assert ws.cell(row=7, column=10).value == 25500.0
    total_values = [ws.cell(row=7, column=c).value for c in range(1, 13)]
    assert 1025000 not in total_values
    # 열 너비 / 틀 고정
    assert ws.column_dimensions["A"].width == exporter.EXCEL_COL_WIDTHS[0]
    assert len(exporter.EXCEL_COL_WIDTHS) == len(exporter.EXCEL_HEADERS)
    assert ws.freeze_panes == "A5"
    assert ws.max_row == 7


def test_excel_export_empty_records_still_valid(tmp_path):
    from openpyxl import load_workbook

    out = tmp_path / "empty.xlsx"
    exporter.export_excel([], str(out), {"company_name": "전자저울 전북총판"})
    ws = load_workbook(str(out)).active
    assert "검색 결과가 없습니다" in ws.cell(row=5, column=1).value
    assert ws.cell(row=6, column=1).value == "합계 (0건)"


def test_excel_export_waiting_record_has_blank_second_fields(tmp_path):
    from openpyxl import load_workbook
    db = Database(str(tmp_path / "w.db"))
    db.save_first_weighing("12가3456", 7000, customer="X", unit_price=0)
    rows = db.search()
    out = tmp_path / "waiting.xlsx"
    exporter.export_excel(rows, str(out), db.get_settings())
    ws = load_workbook(str(out)).active
    assert ws.cell(row=5, column=8).value is None       # 2차 중량 없음
    assert ws.cell(row=5, column=12).value is None      # 비고 없음
    assert ws.max_column == 12                          # 금액/단가 열 없음
    assert ws.cell(row=6, column=1).value == "합계 (1건)"
    db.close()


# =========================================================================== #
# 6. 계량표 HTML (A4 / 80mm) 및 목록 HTML
# =========================================================================== #
@pytest.fixture()
def sample_record():
    return {
        "id": 1, "weigh_no": "W-20270101-001", "vehicle_no": "82가1234",
        "customer": "한국철강", "item": "고철", "driver": "김기사", "note": "1번 창고 입고",
        "unit": "kg",
        "first_weight": 25000.0, "first_time": "2027-01-01 08:00:00",
        "second_weight": 9500.0, "second_time": "2027-01-01 09:30:00",
        "net_weight": 15500.0, "status": "DONE",
        "created_at": "2027-01-01 08:00:00",
    }


def test_ticket_html_a4(sample_record):
    st = {
        "company_name": "전자저울 전북총판", "business_no": "604-09-45608",
        "ceo_name": "강병열", "phone": "063-717-5033",
        "address": "전북특별자치도 전주시 덕진구 만성북로 51-25, 스페이스온 지식산업센터 1층 1057호",
        "ticket_note": "계량 후 이상이 있으면 즉시 연락 바랍니다.",
    }
    html = exporter.build_ticket_html(sample_record, st, "A4", printed_at=datetime(2027, 1, 1, 10, 0))
    assert "<!DOCTYPE html>" in html and 'lang="ko"' in html
    assert "size: A4 portrait" in html
    assert "전자저울 전북총판" in html
    assert "계량증명서" in html
    assert "604-09-45608" in html and "063-717-5033" in html
    assert "만성북로 51-25" in html and "1057호" in html
    assert "W-20270101-001" in html
    assert "82가1234" in html and "한국철강" in html and "고철" in html and "김기사" in html
    assert "25,000.0" in html and "9,500.0" in html and "15,500.0" in html
    # 단가·금액은 계량표에서 빠졌다
    assert "금액" not in html and "단가" not in html
    assert "775,000" not in html and "50 원" not in html
    assert "2027-01-01 08:00:00" in html and "2027-01-01 09:30:00" in html
    assert "1번 창고 입고" in html
    assert "2027-01-01 10:00" in html
    assert "계량 후 이상이 있으면" in html


def test_ticket_html_80mm_receipt(sample_record):
    html = exporter.build_ticket_html(
        sample_record, {"company_name": "전자저울 전북총판", "business_no": "604-09-45608",
                        "phone": "063-717-5033", "address": "전주시", "ceo_name": "강병열"},
        "80mm",
    )
    assert "size: 80mm auto" in html
    assert "font-family:'Malgun Gothic'" in html
    assert "전자저울 전북총판" in html
    assert "계량증명서" in html
    assert "W-20270101-001" in html
    assert "82가1234" in html and "15,500.0 kg" in html
    assert "금액" not in html and "단가" not in html
    assert "775,000" not in html
    assert "차량계량표" not in html            # A4 전용 문구가 섞이지 않는다


def test_ticket_html_escapes_html_and_handles_waiting_record():
    rec = {
        "weigh_no": "W-<b>1</b>", "vehicle_no": "<script>alert(1)</script>",
        "customer": "A&B", "item": "x", "driver": "", "note": "<i>위험</i>",
        "unit": "t",
        "first_weight": 24.5, "first_time": "2027-01-01 08:00:00",
        "second_weight": None, "second_time": None, "net_weight": None,
        "status": "WAITING",
    }
    for fmt in ("A4", "80mm"):
        html = exporter.build_ticket_html(rec, {"company_name": "C"}, fmt)
        assert "<script>" not in html and "&lt;script&gt;" in html
        assert "A&amp;B" in html
        assert "미출차" in html
        assert "24.5" in html or "24.50" in html


def test_list_html_contains_rows_and_totals(sample_record):
    rows = [sample_record, dict(sample_record, weigh_no="W-20270102-001", vehicle_no="55나2222",
                                net_weight=10000.0, customer="군산골재")]
    html = exporter.build_list_html(rows, {"company_name": "전자저울 전북총판"},
                                    date_from="2027-01-01", date_to="2027-01-02")
    assert "size: A4 landscape" in html
    assert "차량 계량 대장" in html
    assert "W-20270101-001" in html and "W-20270102-001" in html
    assert "합계 (2건)" in html
    assert "25,500.0" in html
    # 목록 인쇄에도 금액·단가 열이 없다
    assert "금액" not in html and "단가" not in html
    assert html.count("<th>") == 10
    # 각 데이터 행의 <td> 수가 머리글 열 수와 같아야 한다 (열 밀림 없음)
    body = html.split("<tbody>")[1].split("</tbody>")[0]
    trs = body.split("<tr")[1:]
    assert len(trs) == 3                       # 데이터 2행 + 합계 1행
    for tr in trs[:2]:
        assert tr.count("<td") == 10
    assert "colspan='7'" in trs[2]             # 합계 행: 7 + 1 + 1 + 1 = 10칸


def test_default_excel_filename():
    assert exporter.default_excel_filename("2027-01-01", "2027-01-01") == "계량대장_20270101.xlsx"
    assert exporter.default_excel_filename("2027-01-01", "2027-01-31") == "계량대장_20270101-20270131.xlsx"


def test_money_display_helpers_removed_from_exporter():
    """단가·금액 표시 도우미와 엑셀 열이 모두 빠졌다."""
    assert not hasattr(exporter, "format_money")
    assert not hasattr(exporter, "format_price")
    for h in ("금액", "단가"):
        assert h not in exporter.EXCEL_HEADERS
    assert len(exporter.EXCEL_HEADERS) == len(exporter.EXCEL_COL_WIDTHS) == 12


def test_old_db_file_with_amounts_still_opens_and_new_record_has_zero_amount(tmp_path):
    """예전 버전이 만든 DB(단가·금액이 들어 있는 파일)를 그대로 열고 이어 쓴다."""
    path = str(tmp_path / "old_weighbridge.db")
    db = Database(path)
    old_id = db.save_first_weighing("82가1234", 25000, customer="한국철강",
                                    unit_price=50, unit="kg", price_unit="kg")
    db.complete_second_weighing(old_id, 9500)
    assert db.get(old_id)["amount"] == 775000        # 예전 기록은 그대로 남아 있다
    db.close()

    # 새 버전: 같은 파일을 다시 열어 단가 없이 새 기록을 만든다
    db2 = Database(path)
    rid = db2.save_first_weighing("55나2222", 12000, customer="군산골재", unit="kg")
    assert db2.get(rid)["unit_price"] == 0
    done = db2.complete_second_weighing(rid, 2000)
    assert done["net_weight"] == 10000.0
    assert done["amount"] == 0                        # 금액은 계산하지 않는다(기본값 0)
    # 예전 기록도 그대로 조회·인쇄할 수 있고, 인쇄물에는 금액이 나오지 않는다
    old = db2.get(old_id)
    html = exporter.build_ticket_html(old, db2.get_settings(), "A4")
    assert "15,500.0" in html
    assert "775,000" not in html and "금액" not in html and "단가" not in html
    db2.close()


# =========================================================================== #
# 7. 감량(%) · 1회 단발 계량 · 예전 DB 자동 마이그레이션
# =========================================================================== #
def test_calc_loss_and_final_net():
    # 감량중량 = 기준 x 감량% / 100 (소수 3자리 반올림)
    assert calc_loss_weight(15500, 10) == 1550.0
    assert calc_loss_weight(15500, 0) == 0.0
    assert calc_loss_weight(15500, 0.0) == 0.0
    assert calc_loss_weight(7000, 12.5) == 875.0
    assert calc_loss_weight(1000, 150) == 1000.0          # 100% 로 제한
    assert calc_loss_weight(1000, -5) == 0.0
    # 실중량 = max(0, |1차-2차| - 감량중량)
    assert calc_final_net(25000, 9500, 0) == (15500.0, 0.0)
    assert calc_final_net(25000, 9500, 10) == (13950.0, 1550.0)
    assert calc_final_net(9500, 25000, 10) == (13950.0, 1550.0)   # 순서 반대도 절댓값
    assert calc_final_net(25000, 18000, 10) == (6300.0, 700.0)
    assert calc_final_net(2, 1, 100) == (0.0, 1.0)                # 0 아래로 내려가지 않음


def test_db_loss_pct_and_single_shot_weighing(db):
    t1 = datetime(2027, 1, 5, 8, 0, 0)
    # 1차에 적어 둔 감량%는 2차 완료 때 다시 지정하지 않으면 그 값을 쓴다
    rid = db.save_first_weighing(
        "82가1234", 25000, customer="한국철강", item="고철", driver="김기사",
        site="전주 만성동", note="현장 A", loss_pct=10, unit="kg", when=t1,
    )
    rec = db.get(rid)
    assert rec["site"] == "전주 만성동" and rec["loss_pct"] == 10.0
    assert rec["loss_weight"] == 0.0 and rec["single_shot"] == 0
    done = db.complete_second_weighing(rid, 9500, when=datetime(2027, 1, 5, 9, 0))
    assert done["status"] == "DONE"
    assert done["loss_pct"] == 10.0 and done["loss_weight"] == 1550.0
    assert done["net_weight"] == 13950.0 and done["amount"] == 0

    # 2차 완료 때 감량%를 바꿔 넣으면 그 값으로 계산한다
    rid2 = db.save_first_weighing("55나2222", 12000, unit="kg", when=t1)
    done2 = db.complete_second_weighing(rid2, 2000, loss_pct=5)
    assert done2["loss_pct"] == 5.0 and done2["loss_weight"] == 500.0
    assert done2["net_weight"] == 9500.0

    # 1회 단발 계량: second_weight=0, single_shot=1, status=DONE
    sid = db.save_single_weighing(
        "44라4444", 8000, customer="군산골재", item="모래", driver="박기사",
        site="김제", note="단발", loss_pct=5, unit="kg", when=t1,
    )
    s = db.get(sid)
    assert s["status"] == "DONE" and s["single_shot"] == 1
    assert s["first_weight"] == 8000.0 and s["second_weight"] == 0.0
    assert s["loss_pct"] == 5.0 and s["loss_weight"] == 400.0
    assert s["net_weight"] == 7600.0 and s["amount"] == 0
    assert s["site"] == "김제" and s["note"] == "단발"
    assert s["first_time"] == "2027-01-05 08:00:00" and s["second_time"] == s["first_time"]
    # 대기 목록에는 들지 않고 완료 검색에 바로 잡힌다
    assert db.count_waiting() == 0
    assert [r["id"] for r in db.search_done(vehicle_no="44라")] == [sid]
    totals = db.totals(db.search_done())
    assert totals["count"] == 3
    assert totals["net_weight"] == 13950.0 + 9500.0 + 7600.0


def test_db_update_record_recalculates_with_loss_and_weights(db):
    rid = db.save_first_weighing("82가1234", 25000, customer="한국철강", unit="kg")
    db.complete_second_weighing(rid, 9500, loss_pct=0)
    assert db.get(rid)["net_weight"] == 15500.0
    upd = db.update_record(
        rid, loss_pct=10, site="익산", note="감량 정정",
    )
    assert upd["loss_pct"] == 10.0 and upd["loss_weight"] == 1550.0
    assert upd["net_weight"] == 13950.0 and upd["site"] == "익산"
    # 중량 자체를 고치면 실중량/감량중량도 다시 계산
    upd2 = db.update_record(rid, second_weight=5000.0, first_weight=20000.0)
    assert upd2["loss_weight"] == 1500.0 and upd2["net_weight"] == 13500.0
    # 단발 기록을 고쳐도 single_shot 은 유지되고 실중량만 다시 계산
    sid = db.save_single_weighing("44라4444", 8000, loss_pct=5, unit="kg")
    upd3 = db.update_record(sid, first_weight=10000.0, loss_pct=2.0)
    assert upd3["single_shot"] == 1 and upd3["net_weight"] == 9800.0
    assert upd3["loss_weight"] == 200.0


def test_old_schema_db_file_gets_new_columns_automatically(tmp_path):
    """개편 전 스키마(새 컬럼 없음)로 만든 DB 파일을 열어도 깨지지 않고 이어 쓴다."""
    import sqlite3

    path = str(tmp_path / "legacy.db")
    con = sqlite3.connect(path)
    con.execute(
        """
        CREATE TABLE weighings (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            weigh_no TEXT NOT NULL UNIQUE,
            vehicle_no TEXT NOT NULL DEFAULT '',
            customer TEXT NOT NULL DEFAULT '',
            item TEXT NOT NULL DEFAULT '',
            driver TEXT NOT NULL DEFAULT '',
            note TEXT NOT NULL DEFAULT '',
            unit_price REAL NOT NULL DEFAULT 0,
            unit TEXT NOT NULL DEFAULT 'kg',
            price_unit TEXT NOT NULL DEFAULT 'kg',
            first_weight REAL NOT NULL,
            first_time TEXT NOT NULL,
            second_weight REAL,
            second_time TEXT,
            net_weight REAL,
            amount INTEGER,
            status TEXT NOT NULL DEFAULT 'WAITING',
            created_at TEXT NOT NULL
        )
        """
    )
    con.execute(
        "INSERT INTO weighings (weigh_no, vehicle_no, customer, item, driver, note,"
        " unit_price, unit, price_unit, first_weight, first_time, second_weight,"
        " second_time, net_weight, amount, status, created_at)"
        " VALUES ('W-20261231-001','82가1234','한국철강','고철','김기사','옛 기록',"
        " 50,'kg','kg',25000,'2026-12-31 08:00:00',9500,'2026-12-31 09:00:00',"
        " 15500,775000,'DONE','2026-12-31 08:00:00')"
    )
    con.commit()
    con.close()

    db = Database(path)                 # 열 때 자동 ALTER TABLE
    cur = db._conn.execute("PRAGMA table_info(weighings)").fetchall()
    cols = {r[1] for r in cur}
    assert {"site", "loss_pct", "loss_weight", "single_shot"} <= cols
    old = db.get_by_weigh_no("W-20261231-001")
    assert old["net_weight"] == 15500.0 and old["amount"] == 775000
    assert old["site"] == "" and old["loss_pct"] == 0.0
    assert old["loss_weight"] == 0.0 and old["single_shot"] == 0
    # 옛 기록 인쇄물에 금액은 여전히 나오지 않는다
    html = exporter.build_ticket_html(old, db.get_settings(), "A4")
    assert "15,500.0" in html and "775,000" not in html
    # 새 기록도 정상 저장·완료
    rid = db.save_first_weighing("55나2222", 12000, site="전주", loss_pct=10)
    done = db.complete_second_weighing(rid, 2000)
    assert done["net_weight"] == 9000.0 and done["loss_weight"] == 1000.0
    sid = db.save_single_weighing("44라4444", 5000, loss_pct=0)
    assert db.get(sid)["single_shot"] == 1
    db.close()
    # 다시 열어도 마이그레이션은 한 번만 일어나고 값이 그대로다
    db2 = Database(path)
    assert db2.get(rid)["net_weight"] == 9000.0
    assert db2.get_by_weigh_no("W-20261231-001")["note"] == "옛 기록"
    db2.close()


def test_ticket_with_loss_and_single_shot_html():
    rec = {
        "id": 3, "weigh_no": "W-20270105-001", "vehicle_no": "82가1234",
        "customer": "한국철강", "item": "고철", "driver": "김기사",
        "site": "전주", "note": "", "unit": "kg",
        "first_weight": 25000.0, "first_time": "2027-01-05 08:00:00",
        "second_weight": 9500.0, "second_time": "2027-01-05 09:00:00",
        "loss_pct": 10.0, "loss_weight": 1550.0, "net_weight": 13950.0,
        "single_shot": 0, "status": "DONE",
    }
    for fmt in ("A4", "80mm"):
        html = exporter.build_ticket_html(rec, {"company_name": "C"}, fmt)
        assert "13,950.0" in html
        assert "감량" in html and "10%" in html and "1,550.0" in html
        assert "금액" not in html and "단가" not in html
    # 감량 0 이면 감량 줄이 나오지 않는다 (기존 계량표와 같은 모양)
    rec0 = dict(rec, loss_pct=0.0, loss_weight=0.0, net_weight=15500.0)
    html0 = exporter.build_ticket_html(rec0, {"company_name": "C"}, "A4")
    assert "감량" not in html0

    single = {
        **rec, "weigh_no": "W-20270105-002", "single_shot": 1,
        "first_weight": 8000.0, "second_weight": 0.0, "second_time": rec["first_time"],
        "loss_pct": 5.0, "loss_weight": 400.0, "net_weight": 7600.0,
    }
    html_s = exporter.build_ticket_html(single, {"company_name": "C"}, "A4")
    assert "1회 단발 계량" in html_s and "7,600.0" in html_s
    assert "0.0</span>" not in html_s.split("2차 (영차)")[1].split("</tr>")[0]
    html_s80 = exporter.build_ticket_html(single, {"company_name": "C"}, "80mm")
    assert "1회 단발 계량" in html_s80 and "7,600.0 kg" in html_s80


# =========================================================================== #
# 8. 빠른 선택(자주 쓰는 거래처·품목) · 오늘 품목별 실중량 집계 DB 함수
# =========================================================================== #
def test_db_frequent_customers_and_items_limit_order_and_blank(db):
    # 고객 빈도: 한국철강 5, 군산골재 3, 전주철강 2, 익산산업 2, 나머지 1씩 3곳 + 빈 값 4
    counts = {
        "한국철강": 5, "군산골재": 3, "전주철강": 2, "익산산업": 2,
        "완주산업": 1, "김제철강": 1, "전북대학교": 1,
    }
    items = ["고철", "모래", "철스크랩", "알루미늄", "혼합고철", "비철", "원료"]
    seq = 0
    for name, n in counts.items():
        for _ in range(n):
            seq += 1
            db.save_single_weighing(f"82가{seq:04d}", 1000, customer=name, item=items[seq % len(items)])
    # 빈 거래처·빈 품목은 빠른 선택에서 빠진다
    for _ in range(4):
        db.save_single_weighing("99하9999", 1000, customer="", item="")

    top_c = db.frequent_customers()
    assert len(top_c) == 6                      # 최대 6개 (기본값)
    assert top_c[0] == "한국철강" and top_c[1] == "군산골재"
    assert set(top_c[2:4]) == {"익산산업", "전주철강"}   # 둘 다 2회
    assert len(set(top_c)) == 6 and "" not in top_c       # 중복·빈 값 없음
    assert "전북대학교" not in top_c                     # 1회짜리 3곳 중 하나는 잘린다
    assert len(db.frequent_customers(limit=2)) == 2
    assert db.frequent_customers(limit=2) == ["한국철강", "군산골재"]

    top_i = db.frequent_items()
    assert len(top_i) == 6
    assert "" not in top_i and len(set(top_i)) == 6
    # 모든 품목이 1회 이상이나 15건이 7가지 품목에 고르게 나뉘어 상위 6개까지만 나온다
    assert len(db.frequent_items(limit=100)) == 7

    # 기록이 없는 빈 DB
    empty = Database(str(db.path) + ".empty.db")
    try:
        assert empty.frequent_customers() == []
        assert empty.frequent_items() == []
    finally:
        empty.close()


def test_db_today_item_summary_groups_done_by_item_sorted_desc(db):
    now = datetime.now().replace(microsecond=0)
    # 자정 직후에 테스트해도 오늘 날짜를 벗어나지 않도록 오늘 00:10 을 기준 시각으로 쓴다
    t0 = now.replace(hour=0, minute=10, second=0)
    # 고철 2건: (25,000→9,500, 감량 10% → 13,950) + (30,000→5,200 → 24,800) = 38,750
    r1 = db.save_first_weighing("82가1234", 25000, customer="한국철강", item="고철",
                                when=t0 + timedelta(minutes=1))
    db.complete_second_weighing(r1, 9500, loss_pct=10, when=t0 + timedelta(minutes=11))
    r2 = db.save_first_weighing("11가1111", 30000, customer="전주철강", item="고철",
                                when=t0 + timedelta(minutes=2))
    db.complete_second_weighing(r2, 5200, when=t0 + timedelta(minutes=12))
    # 철스크랩 1건: 15,600→4,100 = 11,500
    r3 = db.save_first_weighing("88다1212", 15600, customer="김제철강", item="철스크랩",
                                when=t0 + timedelta(minutes=3))
    db.complete_second_weighing(r3, 4100, when=t0 + timedelta(minutes=13))
    # 원료(톤 단위) 1건: 12.5t→2.5t = 10t = 10,000 kg
    r4 = db.save_first_weighing("55나2222", 12.5, customer="군산골재", item="원료",
                                unit="t", when=t0 + timedelta(minutes=4))
    db.complete_second_weighing(r4, 2.5, when=t0 + timedelta(minutes=14))
    # 모래 1회 단발: 8,000, 감량 5% → 7,600 (단발도 second_time 이 있어 오늘 완료에 들어간다)
    db.save_single_weighing("44라4444", 8000, customer="군산골재", item="모래",
                            loss_pct=5, when=t0 + timedelta(minutes=20))
    # 품목이 빈 기록도 한 줄로 묶인다: 1회 5,000
    db.save_single_weighing("33가3333", 5000, customer="한국철강", item="",
                            when=t0 + timedelta(minutes=21))

    # --- 오늘 집계에서 빠져야 하는 것들 ------------------------------------
    # 미출차(WAITING) — 오늘 1차만 저장
    db.save_first_weighing("77다3333", 18000, customer="군산골재", item="고철", when=t0 + timedelta(minutes=22))
    # 어제 완료된 기록
    y = t0 - timedelta(hours=12)
    ry = db.save_first_weighing("64바5555", 12400, customer="익산산업", item="알루미늄",
                                when=y - timedelta(minutes=30))
    db.complete_second_weighing(ry, 3900, when=y - timedelta(minutes=10))

    rows = db.today_item_summary(now.strftime("%Y-%m-%d"))
    assert [r["item"] for r in rows] == ["고철", "철스크랩", "원료", "모래", ""]
    assert [r["count"] for r in rows] == [2, 1, 1, 1, 1]
    assert [r["net_weight"] for r in rows] == [38750.0, 11500.0, 10000.0, 7600.0, 5000.0]
    # 내림차순 정렬
    nets = [r["net_weight"] for r in rows]
    assert nets == sorted(nets, reverse=True)
    # 어제 기록·미출차 기록의 품목은 없다
    assert all(r["item"] not in ("알루미늄",) for r in rows)

    totals = db.item_summary_totals(rows)
    assert totals == {"count": 6, "net_weight": 72850.0}

    # 다른 날짜로 부르면 그 날 것만 나온다 (어제: 알루미늄 1건, 12,400→3,900 = 8,500)
    y_rows = db.today_item_summary(y.strftime("%Y-%m-%d"))
    assert y_rows == [{"item": "알루미늄", "count": 1, "net_weight": 8500.0}]


def test_db_today_item_summary_empty_and_tie_break(db):
    # 완료 기록이 없으면 빈 목록, 합계는 0
    assert db.today_item_summary() == []
    assert db.item_summary_totals([]) == {"count": 0, "net_weight": 0.0}

    # 오늘 단발 3건: 실중량이 같으면 건수가 많은 품목이 먼저, 같으면 이름 순
    t0 = datetime.now().replace(hour=0, minute=10, second=0, microsecond=0)
    db.save_single_weighing("11가1111", 5000, item="모래", when=t0 + timedelta(minutes=9))
    db.save_single_weighing("22나2222", 5000, item="모래", when=t0 + timedelta(minutes=8))
    db.save_single_weighing("33가3333", 5000, item="고철", when=t0 + timedelta(minutes=7))
    db.save_single_weighing("44라4444", 5000, item="비철", when=t0 + timedelta(minutes=6))
    rows = db.today_item_summary()          # day 생략 = 오늘
    assert [(r["item"], r["count"]) for r in rows] == [("모래", 2), ("고철", 1), ("비철", 1)]
    assert [(r["item"], r["count"], r["net_weight"]) for r in rows] == [
        ("모래", 2, 10000.0), ("고철", 1, 5000.0), ("비철", 1, 5000.0),
    ]
    assert db.item_summary_totals(rows) == {"count": 4, "net_weight": 20000.0}


# =========================================================================== #
# 9. v8.0 개편: A4 가로 3연식 계량증명서 · show_price 토글 · 수동 1회계량
# =========================================================================== #
def _sample_done_record(**over):
    rec = {
        "id": 1, "weigh_no": "W-20270101-001", "vehicle_no": "82가1234",
        "customer": "한국철강", "item": "고철", "driver": "김기사",
        "site": "전주", "note": "1번 창고 입고", "unit": "kg",
        "first_weight": 25000.0, "first_time": "2027-01-01 08:00:00",
        "second_weight": 9500.0, "second_time": "2027-01-01 09:30:00",
        "loss_pct": 10.0, "loss_weight": 1550.0, "net_weight": 13950.0,
        "unit_price": 50, "amount": 697500, "single_shot": 0,
        "status": "DONE", "created_at": "2027-01-01 08:00:00",
    }
    rec.update(over)
    return rec


def test_three_part_slip_html_default_layout_and_copies():
    st = {
        "company_name": "전자저울 전북총판", "business_no": "604-09-45608",
        "ceo_name": "강병열", "phone": "063-717-5033", "fax": "063-717-5034",
        "address": "전북 전주시 덕진구 만성북로 51-25",
    }
    html = exporter.build_ticket_html(_sample_done_record(), st)      # 기본 = A4_3
    assert "size: A4 landscape" in html
    # 3벌: 공급자 / 보관용 / 공급받는자
    assert "[공급자]" in html and "[  보관용  ]" in html and "[공급받는자]" in html
    assert html.count("계&nbsp;량&nbsp;증&nbsp;명&nbsp;서") == 3
    assert html.count("상기와 같이 계량하였음을 증명함.") == 3
    # 표 행 순서 (샘플 계근표와 동일)
    labels = ["일 자", "번 호", "차량번호", "거래처", "품 명", "총중량", "공차중량",
              "감율 / 감량", "실중량", "계량책임자", "비 고"]
    pos = [html.find(f">{lb}<") for lb in labels]
    assert all(p > 0 for p in pos), pos
    assert pos == sorted(pos)
    assert "(인)" in html and "1번 창고 입고" in html
    # 총중량=2차(영차) 9,500 / 공차중량=1차(공차) 25,000 / 실중량 13,950
    assert "9,500 kg" in html and "25,000 kg" in html and "13,950 kg" in html
    assert "10 %" in html and "1,550 kg" in html
    assert "2027 년 01 월 01 일" in html
    assert "TEL: 063-717-5033" in html and "FAX: 063-717-5034" in html
    assert "만성북로 51-25" in html
    # show_price 꺼짐(기본) -> 단가·금액 줄 없음
    assert ">단 가<" not in html and ">금 액<" not in html
    assert "697,500" not in html and ">50 원<" not in html
    # 잘라 쓰는 점선 2줄
    assert html.count("border-left: 1px dashed") == 2


def test_three_part_slip_single_shot_and_waiting_values():
    single = _sample_done_record(
        single_shot=1, first_weight=8000.0, second_weight=0.0,
        loss_pct=5.0, loss_weight=400.0, net_weight=7600.0,
        note="",
    )
    html = exporter.build_ticket_html(single, {"company_name": "C"})
    # 1회 단발: 총중량=측정값 8,000 / 공차중량=0 / 실중량 7,600
    assert "8,000 kg" in html and "0 kg" in html and "7,600 kg" in html
    assert "5 %" in html and "400 kg" in html


def test_show_price_toggle_on_off_for_slips_and_list():
    rec = _sample_done_record()
    st = {"company_name": "C", "show_price": "0"}
    off = exporter.build_ticket_html(rec, st, "A4_3")
    assert ">단 가<" not in off and ">금 액<" not in off
    assert "697,500" not in off
    on = exporter.build_ticket_html(rec, dict(st, show_price="1"), "A4_3")
    assert ">단 가<" in on and ">금 액<" in on
    assert ">50 원<" in on and ">697,500 원<" in on
    assert on.count("697,500 원") == 3                    # 3벌 모두

    off80 = exporter.build_ticket_html(rec, st, "80mm")
    assert "금액" not in off80 and "697,500" not in off80
    on80 = exporter.build_ticket_html(rec, dict(st, show_price="1"), "80mm")
    assert "금액" in on80 and "697,500 원" in on80 and "50 원" in on80

    offa4 = exporter.build_ticket_html(rec, st, "A4")
    assert "금액" not in offa4 and "697,500" not in offa4
    ona4 = exporter.build_ticket_html(rec, dict(st, show_price="1"), "A4")
    assert "금&nbsp;&nbsp;액" in ona4 and "697,500 원" in ona4

    rows = [rec]
    lst_off = exporter.build_list_html(rows, st)
    assert lst_off.count("<th>") == 10 and "금액" not in lst_off and "697,500" not in lst_off
    lst_on = exporter.build_list_html(rows, dict(st, show_price="1"))
    assert lst_on.count("<th>") == 12 and "금액" in lst_on and "697,500" in lst_on


def test_excel_show_price_toggle_columns_and_totals(db, tmp_path):
    from openpyxl import load_workbook

    rid = db.save_first_weighing(
        "82가1234", 25000, customer="한국철강", item="고철", unit_price=50,
        when=datetime(2027, 1, 1, 8, 0),
    )
    db.complete_second_weighing(rid, 9500, when=datetime(2027, 1, 1, 9, 0))
    rows = db.search_done()
    st = db.get_settings()

    off_path = tmp_path / "off.xlsx"
    exporter.export_excel(rows, str(off_path), dict(st, show_price="0"))
    ws = load_workbook(str(off_path)).active
    assert ws.max_column == 12
    headers = [ws.cell(row=4, column=c).value for c in range(1, 13)]
    assert headers == exporter.EXCEL_HEADERS
    assert "단가" not in headers and "금액" not in headers

    on_path = tmp_path / "on.xlsx"
    exporter.export_excel(rows, str(on_path), dict(st, show_price="1"))
    ws = load_workbook(str(on_path)).active
    assert ws.max_column == 14
    headers = [ws.cell(row=4, column=c).value for c in range(1, 15)]
    assert headers == exporter.EXCEL_HEADERS_PRICE
    assert headers[10] == "단가" and headers[11] == "금액"
    assert ws.cell(row=5, column=10).value == 15500.0      # 실중량
    assert ws.cell(row=5, column=11).value == 50           # 단가
    assert ws.cell(row=5, column=12).value == 775000       # 금액
    assert ws.cell(row=6, column=1).value == "합계 (1건)"
    assert ws.cell(row=6, column=12).value == 775000       # 금액 합계


def test_db_manual_weighing_one_step_and_price(db):
    t = datetime(2027, 1, 5, 10, 0, 0)
    rid = db.save_manual_weighing(
        "82가1234", 12000, 2000, customer="한국철강", item="고철", driver="김기사",
        note="수동", loss_pct=5, unit_price=100, when=t,
    )
    rec = db.get(rid)
    assert rec["status"] == "DONE" and rec["single_shot"] == 0
    assert rec["first_weight"] == 12000.0 and rec["second_weight"] == 2000.0
    assert rec["loss_pct"] == 5.0 and rec["loss_weight"] == 500.0
    assert rec["net_weight"] == 9500.0 and rec["amount"] == 950000
    assert rec["first_time"] == "2027-01-05 10:00:00"
    assert rec["second_time"] == rec["first_time"]
    assert db.count_waiting() == 0

    # 2차 중량 0 -> 단발(single_shot=1)
    sid = db.save_manual_weighing(
        "44라4444", 8000, 0, customer="군산골재", item="모래", loss_pct=5,
        unit_price=100, when=t,
    )
    s = db.get(sid)
    assert s["single_shot"] == 1 and s["second_weight"] == 0.0
    assert s["net_weight"] == 7600.0 and s["amount"] == 760000

    # 단가 단위 t(톤) 환산: 3,000 kg = 3t x 50,000 원/t = 150,000 원
    tid = db.save_manual_weighing(
        "55나2222", 3000, 0, loss_pct=0, unit_price=50000,
        price_unit="t", unit="kg", when=t,
    )
    tr = db.get(tid)
    assert tr["net_weight"] == 3000.0 and tr["amount"] == 150000

    # 1회 단발(save_single_weighing)도 unit_price 를 받아 금액을 계산한다
    sid2 = db.save_single_weighing("66다6666", 2000, unit_price=50, when=t)
    assert db.get(sid2)["amount"] == 100000


def test_v8_new_fields_saved_and_defaults(db):
    """계량 관리 V8.0 — 소속회사·담당자·탑승인원·입/출구분·감량(kg)·순번 저장."""
    from datetime import datetime
    t = datetime(2027, 1, 2, 9, 30, 0)
    rid = db.save_first_weighing(
        "82가1234", 25000, customer="한국철강", item="고철", driver="김기사",
        company_affil="한국철강", manager="김담당", passengers=2, direction="출고",
        loss_kg=500, unit="kg", when=t,
    )
    rec = db.get(rid)
    assert rec["company_affil"] == "한국철강" and rec["manager"] == "김담당"
    assert rec["passengers"] == 2 and rec["direction"] == "출고"
    assert rec["loss_kg"] == 500.0 and rec["seq_no"] == 1
    assert rec["status"] == "WAITING" and rec["net_weight"] is None

    # 감량(kg) 500 은 2차 완료 때도 그대로 kg 로 빠지고 감량%는 자동 계산된다
    done = db.complete_second_weighing(
        rid, 5000, manager="박담당", passengers=1, direction="입고", note="비고 수정",
    )
    assert done["status"] == "DONE"
    assert done["loss_kg"] == 500.0 and done["loss_weight"] == 500.0
    assert done["loss_pct"] == 2.5                # 500 / 20,000 x 100
    assert done["net_weight"] == 19500.0
    assert done["manager"] == "박담당" and done["passengers"] == 1
    assert done["direction"] == "입고" and done["note"] == "비고 수정"

    # 1회 단발·수동 저장도 새 필드를 받고, 감량(kg)을 우선 적용한다
    sid = db.save_single_weighing(
        "44라4444", 8000, company_affil="군산골재", manager="이담당",
        passengers=1, direction="출고", loss_kg=400, when=t,
    )
    srec = db.get(sid)
    assert srec["single_shot"] == 1 and srec["loss_kg"] == 400.0
    assert srec["loss_weight"] == 400.0 and srec["net_weight"] == 7600.0
    assert srec["loss_pct"] == 5.0
    assert srec["company_affil"] == "군산골재" and srec["direction"] == "출고"

    mid = db.save_manual_weighing(
        "33가3333", 12000, 2000, customer="전주철강", item="고철",
        company_affil="전주운수", manager="김담당", passengers=2,
        direction="입고", loss_kg=500, when=t,
    )
    mrec = db.get(mid)
    assert mrec["single_shot"] == 0 and mrec["net_weight"] == 9500.0
    assert mrec["loss_weight"] == 500.0 and mrec["loss_pct"] == 5.0
    assert mrec["company_affil"] == "전주운수" and mrec["passengers"] == 2


def test_v8_update_record_loss_kg_and_reopen_record(db):
    rid = db.save_manual_weighing(
        "64바5555", 12400, 3900, customer="익산산업", item="알루미늄", loss_pct=5,
        company_affil="익산운수", manager="김담당", passengers=2,
    )
    rec = db.get(rid)
    assert rec["net_weight"] == 8075.0 and rec["loss_weight"] == 425.0

    # 감량(kg) 850 으로 고치면 감량%도 10% 로 다시 계산된다
    upd = db.update_record(
        rid, loss_kg=850.0, note="수정", manager="박담당", passengers=3,
        direction="출고", company_affil="익산운수2",
    )
    assert upd["loss_kg"] == 850.0 and upd["loss_weight"] == 850.0
    assert upd["loss_pct"] == 10.0 and upd["net_weight"] == 7650.0
    assert upd["manager"] == "박담당" and upd["passengers"] == 3
    assert upd["direction"] == "출고" and upd["company_affil"] == "익산운수2"

    # 감량(kg) 0 으로 고치면 감량 없음
    upd2 = db.update_record(rid, loss_kg=0.0)
    assert upd2["loss_weight"] == 0.0 and upd2["net_weight"] == 8500.0
    assert upd2["loss_pct"] == 0.0

    # 2차->1차 되돌리기: DONE -> WAITING, 2차 값 지움
    back = db.reopen_record(rid)
    assert back["status"] == "WAITING" and back["second_weight"] is None
    assert back["second_time"] is None and back["net_weight"] is None
    assert back["amount"] is None and back["single_shot"] == 0
    assert back["first_weight"] == 12400.0 and back["vehicle_no"] == "64바5555"
    assert db.count_waiting() == 1
    with pytest.raises(ValueError):
        db.reopen_record(rid)                       # 이미 WAITING 이면 오류
    # 다시 2차 완료 가능
    done = db.complete_second_weighing(rid, 3900, loss_kg=0)
    assert done["status"] == "DONE" and done["net_weight"] == 8500.0


def test_v8_vehicles_table_crud(db):
    assert db.list_vehicles() == []
    v = db.save_vehicle(
        "82가1234", company_affil="한국철강", customer="한국철강", item="고철",
        driver="김기사", manager="김담당", tare_weight=25000, passengers=1,
        direction="입고", note="1번 차량",
    )
    assert v["plate"] == "82가1234" and v["tare_weight"] == 25000.0
    assert v["passengers"] == 1 and v["direction"] == "입고"
    # 담당자 목록(자동완성)에 차량등록 담당자가 들어간다
    assert "김담당" in db.autocomplete_manager()
    db.save_vehicle(
        "77다3333", company_affil="군산골재", customer="군산골재", item="모래",
        driver="박기사", tare_weight=18500, passengers=2, direction="출고",
    )
    assert [x["plate"] for x in db.list_vehicles()] == ["77다3333", "82가1234"]
    # 같은 차량번호로 다시 저장하면 갱신(중복 없음)
    db.save_vehicle("82가1234", company_affil="한국철강2", customer="새거래처",
                    manager="김담당", tare_weight=24000, passengers=3, direction="출고")
    assert len(db.list_vehicles()) == 2
    v2 = db.get_vehicle("82가1234")
    assert v2["company_affil"] == "한국철강2" and v2["tare_weight"] == 24000.0
    assert v2["passengers"] == 3 and v2["direction"] == "출고"
    # 검색
    assert [x["plate"] for x in db.list_vehicles("군산")] == ["77다3333"]
    assert [x["plate"] for x in db.list_vehicles("82가")] == ["82가1234"]
    assert db.list_vehicles("없는차") == []
    # 삭제
    assert db.delete_vehicle("77다3333") is True
    assert db.delete_vehicle("77다3333") is False
    assert [x["plate"] for x in db.list_vehicles()] == ["82가1234"]
    with pytest.raises(ValueError):
        db.save_vehicle("  ")


def test_v8_old_schema_gets_new_columns_and_vehicles_table(tmp_path):
    import sqlite3

    path = str(tmp_path / "legacy_v8.db")
    con = sqlite3.connect(path)
    con.execute(
        """
        CREATE TABLE weighings (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            weigh_no TEXT NOT NULL UNIQUE,
            vehicle_no TEXT NOT NULL DEFAULT '',
            customer TEXT NOT NULL DEFAULT '',
            item TEXT NOT NULL DEFAULT '',
            driver TEXT NOT NULL DEFAULT '',
            note TEXT NOT NULL DEFAULT '',
            unit_price REAL NOT NULL DEFAULT 0,
            unit TEXT NOT NULL DEFAULT 'kg',
            price_unit TEXT NOT NULL DEFAULT 'kg',
            first_weight REAL NOT NULL,
            first_time TEXT NOT NULL,
            second_weight REAL,
            second_time TEXT,
            net_weight REAL,
            amount INTEGER,
            status TEXT NOT NULL DEFAULT 'WAITING',
            created_at TEXT NOT NULL
        )
        """
    )
    con.commit()
    con.close()
    db = Database(path)
    cur = db._conn.execute("PRAGMA table_info(weighings)").fetchall()
    cols = {r[1] for r in cur}
    assert {"company_affil", "manager", "passengers", "direction", "loss_kg", "seq_no"} <= cols
    tables = {r[0] for r in db._conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    assert "vehicles" in tables
    rid = db.save_first_weighing(
        "55나2222", 12000, company_affil="전주운수", manager="김담당",
        passengers=2, direction="입고", loss_kg=1000,
    )
    done = db.complete_second_weighing(rid, 2000)
    assert done["net_weight"] == 9000.0 and done["loss_weight"] == 1000.0
    assert done["company_affil"] == "전주운수" and done["passengers"] == 2
    db.save_vehicle("55나2222", tare_weight=12000)
    assert db.get_vehicle("55나2222")["tare_weight"] == 12000.0
    db.close()


def test_three_part_slip_pdf_is_one_landscape_page(tmp_path):
    pytest.importorskip("PySide6")
    os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
    from PySide6.QtWidgets import QApplication
    app = QApplication.instance() or QApplication(["ci200-core-test"])  # noqa: F841
    html = exporter.build_ticket_html(
        _sample_done_record(), {"company_name": "C", "show_price": "1"}, "A4_3",
    )
    out = tmp_path / "slip_3part.pdf"
    exporter.html_to_pdf(html, str(out), "A4_3")
    data = out.read_bytes()
    assert data[:4] == b"%PDF" and len(data) > 2000
    box = re.search(rb"/MediaBox\s*\[\s*0\s+0\s+([0-9.]+)\s+([0-9.]+)", data)
    assert box is not None, "MediaBox not found"
    w, h = float(box.group(1)), float(box.group(2))
    assert w > h                                   # 가로
    assert 800 < w < 880 and 560 < h < 620         # A4 가로 (842 x 595 pt 부근)


def test_settings_defaults_allow_unstable_and_vehicle_popup(db):
    """불안정(US) 계량 허용 · 차량번호 클릭 목록 설정 기본값(둘 다 ON)과 저장."""
    st = db.get_settings()
    assert st["allow_unstable"] == "1"           # 불안정(US) 중량도 기본 허용
    assert st["vehicle_popup_enabled"] == "1"   # 차량번호 클릭 목록 기본 표시
    assert db.get_setting("allow_unstable") == "1"
    assert db.get_setting("vehicle_popup_enabled") == "1"
    db.set_settings({"allow_unstable": "0", "vehicle_popup_enabled": "0"})
    assert db.get_setting("allow_unstable") == "0"
    assert db.get_setting("vehicle_popup_enabled") == "0"
    db.set_setting("allow_unstable", "1")
    assert db.get_setting("allow_unstable") == "1"
    assert db.get_setting("vehicle_popup_enabled") == "0"


def test_saved_vehicle_numbers_registered_first_then_past_dedup(db):
    """차량번호 드롭다운 목록 — 차량등록 먼저, 그다음 과거 계량(중복·공백 정리)."""
    t0 = datetime(2027, 1, 1, 9, 0, 0)
    plans = (("82가1111", 0), (" 55나2222 ", 1), ("82가1111", 2), ("77다3333", 3))
    for idx, (plate, hours) in enumerate(plans):
        rid = db.save_first_weighing(
            plate, 10000 + idx, when=t0 + timedelta(hours=hours),
        )
        db.complete_second_weighing(
            rid, 1000, when=t0 + timedelta(hours=hours, minutes=5),
        )
    # 빈 차량번호 기록은 목록에 넣지 않는다
    empty = db.save_first_weighing("   ", 5000, when=t0 + timedelta(hours=5))
    db.complete_second_weighing(empty, 500, when=t0 + timedelta(hours=5, minutes=5))

    db.save_vehicle("99하9999", company_affil="새운수")
    db.save_vehicle("11가1111", company_affil="전주운수")
    db.save_vehicle("55나2222", company_affil="한국철강")   # 과거 기록과 겹치면 한 번만

    # 차량등록(차량번호 오름차순) 먼저 → 과거 계량(많이 나온 번호 → 최근 순)
    assert db.saved_vehicle_numbers() == [
        "11가1111", "55나2222", "99하9999", "82가1111", "77다3333",
    ]
    # 목록에 빈 값·중복은 없다
    vals = db.saved_vehicle_numbers()
    assert len(vals) == len(set(vals)) and "" not in vals

    # 차량번호별 가장 최근 계량 기록 (자동 채움 fallback)
    latest = db.latest_weighing_by_vehicle("82가1111")
    assert latest is not None and latest["first_weight"] == 10002.0   # 11시 기록
    assert db.latest_weighing_by_vehicle(" 55나2222 ")["first_weight"] == 10001.0
    assert db.get_vehicle_or_latest("55나2222")["company_affil"] == "한국철강"
    assert db.get_vehicle_or_latest("82가1111")["first_weight"] == 10002.0
    assert db.latest_weighing_by_vehicle("없는번호") is None
    assert db.latest_weighing_by_vehicle("") is None
    assert db.get_vehicle_or_latest("없는번호") is None


if __name__ == "__main__":
    sys.exit(pytest.main([__file__, "-v"]))
