# -*- coding: utf-8 -*-
"""계근(차량 계량) SQLite 데이터베이스.

테이블
------
weighings : 계량 1건 (1차 계량 = 입차, 2차 계량 = 출차)
settings  : 회사 정보 / COM 포트 / 인쇄 양식 등 환경설정 (key-value)

계량 흐름
---------
1) 1차 계량: save_first_weighing() -> 상태 WAITING (미출차 대기)
2) 2차 계량: complete_second_weighing(id, 2차중량)
     실중량 = |1차 - 2차|
     상태 DONE

감량 (현장 표준 UI)
--------------------
1차·2차 중량 차이(|1차 - 2차|)에서 감량(%)만큼 뺀 값이 실중량이다.
    감량중량 = |1차 - 2차| x 감량% / 100
    실중량   = |1차 - 2차| - 감량중량   (0 아래로는 내려가지 않음)
감량%는 loss_pct, 계산된 감량중량은 loss_weight 컬럼에 함께 저장한다.

1회 단발 계량
-------------
1차·2차 구분 없이 한 번 잰 중량을 그대로 실중량(감량% 적용)으로 저장한다.
second_weight=0, single_shot=1, status=DONE 으로 저장된다.

메인 화면 좌측 상단 패널 (빠른 선택 · 오늘 품목별 집계)
------------------------------------------------------
frequent_customers()/frequent_items() : 계량 기록이 많은 순서의 거래처·품목 (빈 값 제외)
today_item_summary(day)              : 그날(기본 오늘) DONE 기록을 품목별로 묶은
                                        [{item, count, net_weight(kg)}] — 실중량 내림차순
item_summary_totals(rows)            : 품목별 목록의 총 건수·총 실중량(kg)

불안정(US) 중량 허용 (allow_unstable 설정)
----------------------------------------
allow_unstable 가 '1'(기본)이면 저울 상태가 ST(안정)이 아니어도 US(불안정)이면
계량(F8)으로 저장할 수 있다. OL(과부하)이나 연결이 끊긴 상태는 여전히 막히며,
수동 입력은 설정과 관계없이 항상 된다.

차량번호 클릭 목록 (vehicle_popup_enabled 설정)
----------------------------------------------
saved_vehicle_numbers() : 차량등록(vehicles) 차량번호를 먼저, 이어서 과거 weighings 의
                          차량번호를 중복 없이 돌려준다 (차량 번호 칸 드롭다운용).
latest_weighing_by_vehicle(plate) : 같은 차량번호의 가장 최근 계량 기록 — 차량등록에
                          없는 차량번호를 골랐을 때 폼 자동 채우기용.

단가·금액 (show_price 설정)
----------------------------
DB 의 unit_price / price_unit / amount 컬럼은 예전 버전 DB 와 호환되도록
그대로 둔다. 환경설정 show_price 가 '1' 이면 화면·계량증명서·엑셀에
단가와 금액(실중량 x 단가, price_unit kg/t 환산)을 표시하고,
기본값 '0' 이면 표시하지 않는다(저장되는 단가·금액은 0).

1회(수동) 계량
--------------
save_manual_weighing() : 1차·2차 중량을 한 번에 직접 입력해 바로 DONE 으로 저장.
예전 버전이 만든 DB 파일에 새 컬럼(site, loss_pct, loss_weight, single_shot)이
없으면 열 때 자동으로 추가한다.
"""

from __future__ import annotations

import os
import sqlite3
import threading
from datetime import datetime
from decimal import Decimal, ROUND_HALF_UP
from typing import Any, Dict, Iterable, List, Optional

STATUS_WAITING = "WAITING"
STATUS_DONE = "DONE"

# 무게 단위 환산 (kg 기준)
UNIT_TO_KG = {"kg": Decimal("1"), "t": Decimal("1000"), "g": Decimal("0.001"), "lb": Decimal("0.45359237")}

DEFAULT_SETTINGS: Dict[str, str] = {
    "company_name": "전자저울 전북총판",
    "business_no": "604-09-45608",
    "ceo_name": "강병열",
    "phone": "063-717-5033",
    "address": "전북특별자치도 전주시 덕진구 만성북로 51-25, 스페이스온 지식산업센터 1층 1057호",
    "unit": "kg",             # 계량 단위
    "price_unit": "kg",       # 단가 단위 (kg 또는 t)
    "com_port": "COM1",
    "baudrate": "9600",
    "print_format": "A4_3",   # A4_3(가로 3연식, 기본) | A4 | 80mm
    "show_price": "0",        # '1' 이면 단가·금액 표시 (기본 숨김)
    "auto_print": "1",        # '1' 이면 계량 완료 시 계량증명서 자동 출력
    "allow_unstable": "1",    # '1' 이면 불안정(US) 중량도 계량 허용 (기본 허용)
    "vehicle_popup_enabled": "1",  # '1' 이면 차량 번호 칸을 누를 때 저장 차량번호 목록 표시
    "fax": "",
    "weigh_prefix": "W",      # 계량번호 접두어 -> W-20270101-001
    "ticket_note": "계량 후 이상이 있으면 즉시 연락 바랍니다.",
}

_WEIGHING_COLUMNS = [
    "id", "weigh_no", "vehicle_no", "customer", "item", "driver", "site", "note",
    "unit_price", "unit", "price_unit",
    "first_weight", "first_time", "second_weight", "second_time",
    "loss_pct", "loss_weight", "net_weight", "amount", "single_shot",
    "status", "created_at",
]

# 예전 DB 파일에 없으면 자동으로 추가(ALTER TABLE)하는 컬럼들
_NEW_COLUMNS = [
    ("site", "TEXT NOT NULL DEFAULT ''"),
    ("loss_pct", "REAL NOT NULL DEFAULT 0"),
    ("loss_weight", "REAL NOT NULL DEFAULT 0"),
    ("single_shot", "INTEGER NOT NULL DEFAULT 0"),
    # --- 계량 관리 V8.0 화면(소속 회사 · 담당자 · 탑승 인원 · 입/출구분 · 감량(kg) · 순번) ---
    ("company_affil", "TEXT NOT NULL DEFAULT ''"),
    ("manager", "TEXT NOT NULL DEFAULT ''"),
    ("passengers", "INTEGER NOT NULL DEFAULT 0"),
    ("direction", "TEXT NOT NULL DEFAULT '입고'"),
    ("loss_kg", "REAL NOT NULL DEFAULT 0"),
    ("seq_no", "INTEGER NOT NULL DEFAULT 0"),
]


def now_str(dt: Optional[datetime] = None) -> str:
    return (dt or datetime.now()).strftime("%Y-%m-%d %H:%M:%S")


def _to_decimal(value: Any) -> Decimal:
    if isinstance(value, Decimal):
        return value
    return Decimal(str(value))


def convert_weight(value: float, from_unit: str, to_unit: str) -> float:
    """무게 단위 환산 (kg <-> t). 같은 단위면 그대로."""
    from_unit = (from_unit or "kg").lower()
    to_unit = (to_unit or "kg").lower()
    if from_unit == to_unit:
        return float(value)
    if from_unit not in UNIT_TO_KG or to_unit not in UNIT_TO_KG:
        raise ValueError(f"unsupported unit conversion: {from_unit} -> {to_unit}")
    kg = _to_decimal(value) * UNIT_TO_KG[from_unit]
    return float(kg / UNIT_TO_KG[to_unit])


def calc_net_weight(first_weight: float, second_weight: float) -> float:
    """1차·2차 중량 차이 = |1차 - 2차| (소수 3자리 반올림)."""
    net = abs(_to_decimal(first_weight) - _to_decimal(second_weight))
    net = net.quantize(Decimal("0.001"), rounding=ROUND_HALF_UP)
    return float(net)


def calc_loss_weight(base_weight: float, loss_pct: float = 0.0) -> float:
    """기준 중량(|1차-2차|)과 감량(%)으로 감량중량을 계산한다 (소수 3자리 반올림).

    loss_pct 는 0~100 으로 제한한다. 0 이면 0.
    """
    pct = _to_decimal(loss_pct or 0)
    if pct <= 0:
        return 0.0
    if pct > 100:
        pct = Decimal("100")
    base = abs(_to_decimal(base_weight))
    loss = (base * pct / Decimal("100")).quantize(Decimal("0.001"), rounding=ROUND_HALF_UP)
    return float(loss)


def calc_final_net(
    first_weight: float, second_weight: float, loss_pct: float = 0.0,
) -> tuple[float, float]:
    """실중량과 감량중량을 계산한다.

    기준 = |1차 - 2차|, 감량중량 = 기준 x 감량%/100,
    실중량 = max(0, 기준 - 감량중량) (소수 3자리 반올림).
    """
    base = _to_decimal(calc_net_weight(first_weight, second_weight))
    loss = _to_decimal(calc_loss_weight(float(base), loss_pct))
    net = max(Decimal("0"), base - loss)
    net = net.quantize(Decimal("0.001"), rounding=ROUND_HALF_UP)
    return float(net), float(loss)


def calc_loss_pair(base_weight: float, loss_pct: float = 0.0, loss_kg: float = 0.0) -> tuple:
    """(감량중량, 적용 감량%) — 감량(kg)이 0보다 크면 kg 고정값을 우선 적용한다.

    감량(kg) 입력이 없으면 예전 방식(감량% * |1차-2차|)을 그대로 쓴다.
    """
    base = abs(_to_decimal(base_weight))
    if loss_kg is not None and float(loss_kg) > 0:
        loss = min(base, _to_decimal(loss_kg))
        loss = loss.quantize(Decimal("0.001"), rounding=ROUND_HALF_UP)
        if loss > base:
            loss = base
        pct = 0.0
        if base > 0:
            pct = float((loss / base * Decimal("100")).quantize(
                Decimal("0.0001"), rounding=ROUND_HALF_UP))
        return float(loss), pct
    pct_v = max(0.0, min(100.0, float(loss_pct or 0)))
    return float(calc_loss_weight(float(base), pct_v)), pct_v


def calc_net_amount(
    first_weight: float,
    second_weight: float,
    unit_price: float,
    unit: str = "kg",
    price_unit: Optional[str] = None,
) -> tuple[float, int]:
    """1차·2차 중량으로 실중량과 금액을 계산한다 (DB 호환용 내부 계산).

    - 실중량 = |1차 - 2차| (계량 단위 그대로, 소수 3자리 반올림)
    - 금액   = 실중량을 단가 단위(price_unit)로 환산 x 단가 (원 단위 반올림)
    """
    price_unit = price_unit or unit
    net = calc_net_weight(first_weight, second_weight)
    net_priced = convert_weight(float(net), unit, price_unit)
    amount = (_to_decimal(net_priced) * _to_decimal(unit_price)).quantize(
        Decimal("1"), rounding=ROUND_HALF_UP
    )
    return float(net), int(amount)


class Database:
    """SQLite 래퍼. GUI 스레드와 테스트에서 같이 써도 되도록 lock 을 건다."""

    def __init__(self, path: str = "weighbridge.db"):
        self.path = path
        self._lock = threading.RLock()
        if path != ":memory:":
            parent = os.path.dirname(os.path.abspath(path))
            if parent and not os.path.isdir(parent):
                os.makedirs(parent, exist_ok=True)
        self._conn = sqlite3.connect(path, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        with self._lock:
            self._conn.execute("PRAGMA journal_mode=WAL")
            self._conn.execute("PRAGMA foreign_keys=ON")
            self._create_schema()
            self._seed_settings()

    # ------------------------------------------------------------------ #
    # 스키마
    # ------------------------------------------------------------------ #
    def _create_schema(self) -> None:
        cur = self._conn.cursor()
        cur.execute(
            """
            CREATE TABLE IF NOT EXISTS weighings (
                id            INTEGER PRIMARY KEY AUTOINCREMENT,
                weigh_no      TEXT NOT NULL UNIQUE,
                vehicle_no    TEXT NOT NULL DEFAULT '',
                customer      TEXT NOT NULL DEFAULT '',
                item          TEXT NOT NULL DEFAULT '',
                driver        TEXT NOT NULL DEFAULT '',
                site          TEXT NOT NULL DEFAULT '',
                note          TEXT NOT NULL DEFAULT '',
                unit_price    REAL NOT NULL DEFAULT 0,
                unit          TEXT NOT NULL DEFAULT 'kg',
                price_unit    TEXT NOT NULL DEFAULT 'kg',
                first_weight  REAL NOT NULL,
                first_time    TEXT NOT NULL,
                second_weight REAL,
                second_time   TEXT,
                loss_pct      REAL NOT NULL DEFAULT 0,
                loss_kg       REAL NOT NULL DEFAULT 0,
                loss_weight   REAL NOT NULL DEFAULT 0,
                net_weight    REAL,
                amount        INTEGER,
                single_shot   INTEGER NOT NULL DEFAULT 0,
                company_affil TEXT NOT NULL DEFAULT '',
                manager       TEXT NOT NULL DEFAULT '',
                passengers    INTEGER NOT NULL DEFAULT 0,
                direction     TEXT NOT NULL DEFAULT '입고',
                seq_no        INTEGER NOT NULL DEFAULT 0,
                status        TEXT NOT NULL DEFAULT 'WAITING',
                created_at    TEXT NOT NULL
            )
            """
        )
        self._migrate_schema(cur)
        cur.execute(
            """
            CREATE TABLE IF NOT EXISTS vehicles (
                plate          TEXT PRIMARY KEY,
                company_affil  TEXT NOT NULL DEFAULT '',
                customer       TEXT NOT NULL DEFAULT '',
                item           TEXT NOT NULL DEFAULT '',
                driver         TEXT NOT NULL DEFAULT '',
                manager        TEXT NOT NULL DEFAULT '',
                tare_weight    REAL NOT NULL DEFAULT 0,
                passengers     INTEGER NOT NULL DEFAULT 0,
                direction      TEXT NOT NULL DEFAULT '입고',
                note           TEXT NOT NULL DEFAULT '',
                updated_at     TEXT NOT NULL DEFAULT ''
            )
            """
        )
        cur.execute(
            """
            CREATE TABLE IF NOT EXISTS settings (
                key   TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """
        )
        cur.execute("CREATE INDEX IF NOT EXISTS idx_weighings_status ON weighings(status)")
        cur.execute("CREATE INDEX IF NOT EXISTS idx_weighings_vehicle ON weighings(vehicle_no)")
        cur.execute("CREATE INDEX IF NOT EXISTS idx_weighings_first_time ON weighings(first_time)")
        cur.execute("CREATE INDEX IF NOT EXISTS idx_weighings_second_time ON weighings(second_time)")
        self._conn.commit()

    def _migrate_schema(self, cur: sqlite3.Cursor) -> None:
        """예전 버전이 만든 DB 파일에 없는 새 컬럼을 안전하게 추가한다."""
        existing = {row[1] for row in cur.execute("PRAGMA table_info(weighings)").fetchall()}
        for name, ddl in _NEW_COLUMNS:
            if name not in existing:
                cur.execute(f"ALTER TABLE weighings ADD COLUMN {name} {ddl}")
        self._conn.commit()

    def _seed_settings(self) -> None:
        cur = self._conn.cursor()
        for k, v in DEFAULT_SETTINGS.items():
            cur.execute("INSERT OR IGNORE INTO settings(key, value) VALUES(?, ?)", (k, v))
        self._conn.commit()

    def close(self) -> None:
        with self._lock:
            try:
                self._conn.commit()
            finally:
                self._conn.close()

    # ------------------------------------------------------------------ #
    # 설정
    # ------------------------------------------------------------------ #
    def get_settings(self) -> Dict[str, str]:
        with self._lock:
            rows = self._conn.execute("SELECT key, value FROM settings").fetchall()
        data = dict(DEFAULT_SETTINGS)
        data.update({r["key"]: r["value"] for r in rows})
        return data

    def get_setting(self, key: str, default: Optional[str] = None) -> Optional[str]:
        with self._lock:
            row = self._conn.execute("SELECT value FROM settings WHERE key=?", (key,)).fetchone()
        if row is not None:
            return row["value"]
        return DEFAULT_SETTINGS.get(key, default)

    def set_setting(self, key: str, value: Any) -> None:
        with self._lock:
            self._conn.execute(
                "INSERT INTO settings(key, value) VALUES(?, ?) "
                "ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                (key, str(value)),
            )
            self._conn.commit()

    def set_settings(self, values: Dict[str, Any]) -> None:
        with self._lock:
            cur = self._conn.cursor()
            for k, v in values.items():
                cur.execute(
                    "INSERT INTO settings(key, value) VALUES(?, ?) "
                    "ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                    (k, str(v)),
                )
            self._conn.commit()

    def get_int_setting(self, key: str, default: int = 0) -> int:
        try:
            return int(float(self.get_setting(key) or default))
        except (TypeError, ValueError):
            return default

    # ------------------------------------------------------------------ #
    # 계량번호
    # ------------------------------------------------------------------ #
    def next_weigh_no(self, when: Optional[datetime] = None) -> str:
        """W-YYYYMMDD-001 형식의 다음 계량번호."""
        when = when or datetime.now()
        prefix = self.get_setting("weigh_prefix") or "W"
        day = when.strftime("%Y%m%d")
        head = f"{prefix}-{day}-"
        with self._lock:
            rows = self._conn.execute(
                "SELECT weigh_no FROM weighings WHERE weigh_no LIKE ?", (head + "%",)
            ).fetchall()
        max_seq = 0
        for r in rows:
            try:
                max_seq = max(max_seq, int(r["weigh_no"].rsplit("-", 1)[1]))
            except (ValueError, IndexError):
                continue
        return f"{head}{max_seq + 1:03d}"

    # ------------------------------------------------------------------ #
    # 1차 계량 (입차)
    # ------------------------------------------------------------------ #
    def save_first_weighing(
        self,
        vehicle_no: str,
        weight: float,
        *,
        customer: str = "",
        item: str = "",
        driver: str = "",
        site: str = "",
        note: str = "",
        loss_pct: float = 0.0,
        loss_kg: Optional[float] = None,
        unit_price: float = 0,
        unit: Optional[str] = None,
        price_unit: Optional[str] = None,
        company_affil: str = "",
        manager: str = "",
        passengers: int = 0,
        direction: str = "입고",
        seq_no: Optional[int] = None,
        when: Optional[datetime] = None,
        weigh_no: Optional[str] = None,
    ) -> int:
        """1차 계량을 WAITING 상태로 저장하고 id 를 돌려준다."""
        when = when or datetime.now()
        ts = now_str(when)
        unit = unit or self.get_setting("unit") or "kg"
        price_unit = price_unit or self.get_setting("price_unit") or unit
        with self._lock:
            wno = weigh_no or self.next_weigh_no(when)
            seq = self._seq_from_weigh_no(wno) if seq_no is None else int(seq_no)
            cur = self._conn.execute(
                """
                INSERT INTO weighings
                    (weigh_no, vehicle_no, customer, item, driver, site, note,
                     loss_pct, loss_kg, unit_price, unit, price_unit,
                     first_weight, first_time, company_affil, manager,
                     passengers, direction, seq_no, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    wno, vehicle_no.strip(), customer.strip(), item.strip(),
                    driver.strip(), site.strip(), note.strip(), float(loss_pct or 0),
                    float(loss_kg or 0), float(unit_price or 0), unit, price_unit,
                    float(weight), ts, company_affil.strip(), manager.strip(),
                    int(passengers or 0), (direction or "입고").strip() or "입고", seq,
                    STATUS_WAITING, ts,
                ),
            )
            self._conn.commit()
            return int(cur.lastrowid)

    @staticmethod
    def _seq_from_weigh_no(weigh_no: str) -> int:
        """계량번호 끝자리(W-20270102-001 -> 1)로 순번을 구한다."""
        try:
            return int(str(weigh_no).rsplit("-", 1)[1])
        except (ValueError, IndexError):
            return 0

    def save_single_weighing(
        self,
        vehicle_no: str,
        weight: float,
        *,
        customer: str = "",
        item: str = "",
        driver: str = "",
        site: str = "",
        note: str = "",
        loss_pct: float = 0.0,
        loss_kg: Optional[float] = None,
        unit_price: float = 0,
        unit: Optional[str] = None,
        price_unit: Optional[str] = None,
        company_affil: str = "",
        manager: str = "",
        passengers: int = 0,
        direction: str = "입고",
        seq_no: Optional[int] = None,
        when: Optional[datetime] = None,
        weigh_no: Optional[str] = None,
    ) -> int:
        """1회 단발 계량: 한 번 잰 중량을 그대로 실중량(감량 적용)으로 DONE 저장한다."""
        when = when or datetime.now()
        ts = now_str(when)
        unit = unit or self.get_setting("unit") or "kg"
        price_unit = price_unit or self.get_setting("price_unit") or unit
        base = calc_net_weight(float(weight), 0.0)
        loss_w, pct = calc_loss_pair(base, float(loss_pct or 0), float(loss_kg or 0))
        net = max(0.0, round(base - loss_w, 3))
        amount = self._calc_amount(net, unit, price_unit, float(unit_price or 0))
        with self._lock:
            wno = weigh_no or self.next_weigh_no(when)
            seq = self._seq_from_weigh_no(wno) if seq_no is None else int(seq_no)
            cur = self._conn.execute(
                """
                INSERT INTO weighings
                    (weigh_no, vehicle_no, customer, item, driver, site, note,
                     loss_pct, loss_kg, loss_weight, unit_price, unit, price_unit,
                     first_weight, first_time, second_weight, second_time,
                     net_weight, amount, single_shot, company_affil, manager,
                     passengers, direction, seq_no, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    wno, vehicle_no.strip(), customer.strip(), item.strip(),
                    driver.strip(), site.strip(), note.strip(),
                    pct, float(loss_kg or 0), loss_w, float(unit_price or 0), unit, price_unit,
                    float(weight), ts, 0.0, ts, net, amount, 1,
                    company_affil.strip(), manager.strip(), int(passengers or 0),
                    (direction or "입고").strip() or "입고", seq, STATUS_DONE, ts,
                ),
            )
            self._conn.commit()
            return int(cur.lastrowid)

    def save_manual_weighing(
        self,
        vehicle_no: str,
        first_weight: float,
        second_weight: float,
        *,
        customer: str = "",
        item: str = "",
        driver: str = "",
        site: str = "",
        note: str = "",
        loss_pct: float = 0.0,
        loss_kg: Optional[float] = None,
        unit_price: float = 0,
        unit: Optional[str] = None,
        price_unit: Optional[str] = None,
        company_affil: str = "",
        manager: str = "",
        passengers: int = 0,
        direction: str = "입고",
        seq_no: Optional[int] = None,
        when: Optional[datetime] = None,
        weigh_no: Optional[str] = None,
    ) -> int:
        """1회(수동) 계량 — 1차·2차 중량을 직접 입력해 한 번에 DONE 으로 저장한다.

        실중량 = |1차 - 2차| - 감량중량 (감량(kg) 우선, 없으면 감량% 적용),
        금액 = 실중량 x 단가. second_weight 가 0 이면 single_shot=1(단발) 로 저장한다.
        """
        when = when or datetime.now()
        ts = now_str(when)
        unit = unit or self.get_setting("unit") or "kg"
        price_unit = price_unit or self.get_setting("price_unit") or unit
        w1 = float(first_weight)
        w2 = float(second_weight or 0)
        base = calc_net_weight(w1, w2)
        loss_w, pct = calc_loss_pair(base, float(loss_pct or 0), float(loss_kg or 0))
        net = max(0.0, round(base - loss_w, 3))
        amount = self._calc_amount(net, unit, price_unit, float(unit_price or 0))
        single = 1 if abs(w2) < 1e-9 else 0
        with self._lock:
            wno = weigh_no or self.next_weigh_no(when)
            seq = self._seq_from_weigh_no(wno) if seq_no is None else int(seq_no)
            cur = self._conn.execute(
                """
                INSERT INTO weighings
                    (weigh_no, vehicle_no, customer, item, driver, site, note,
                     loss_pct, loss_kg, loss_weight, unit_price, unit, price_unit,
                     first_weight, first_time, second_weight, second_time,
                     net_weight, amount, single_shot, company_affil, manager,
                     passengers, direction, seq_no, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    wno, vehicle_no.strip(), customer.strip(), item.strip(),
                    driver.strip(), site.strip(), note.strip(),
                    pct, float(loss_kg or 0), loss_w, float(unit_price or 0), unit, price_unit,
                    w1, ts, w2, ts, net, amount, single,
                    company_affil.strip(), manager.strip(), int(passengers or 0),
                    (direction or "입고").strip() or "입고", seq, STATUS_DONE, ts,
                ),
            )
            self._conn.commit()
            return int(cur.lastrowid)

    # ------------------------------------------------------------------ #
    # 2차 계량 (출차) -> 실중량/금액 계산
    # ------------------------------------------------------------------ #
    def complete_second_weighing(
        self,
        record_id: int,
        second_weight: float,
        *,
        unit_price: Optional[float] = None,
        note: Optional[str] = None,
        loss_pct: Optional[float] = None,
        loss_kg: Optional[float] = None,
        manager: Optional[str] = None,
        passengers: Optional[int] = None,
        direction: Optional[str] = None,
        when: Optional[datetime] = None,
    ) -> Dict[str, Any]:
        """대기 중인 기록에 2차 중량을 넣고 실중량(감량 반영)/금액을 계산해 DONE 으로 바꾼다.

        감량(kg)이 입력돼 있으면(|loss_kg|>0) 그 kg 을 우선 적용하고 감량%는 자동 계산해 저장한다.
        """
        when = when or datetime.now()
        with self._lock:
            row = self._conn.execute("SELECT * FROM weighings WHERE id=?", (record_id,)).fetchone()
            if row is None:
                raise KeyError(f"weighing id {record_id} not found")
            if row["status"] != STATUS_WAITING:
                raise ValueError(f"weighing id {record_id} is not WAITING (status={row['status']})")
            price = float(row["unit_price"] if unit_price is None else unit_price)
            pct_in = float(row["loss_pct"] or 0) if loss_pct is None else float(loss_pct)
            lkg_in = float(row["loss_kg"] or 0) if loss_kg is None else float(loss_kg or 0)
            if loss_pct is not None and loss_kg is None:
                lkg_in = 0.0
            base = calc_net_weight(row["first_weight"], second_weight)
            loss_w, pct = calc_loss_pair(base, pct_in, lkg_in)
            net = max(0.0, round(base - loss_w, 3))
            amount = self._calc_amount(net, row["unit"], row["price_unit"], price)
            new_note = row["note"] if note is None else note
            new_manager = row["manager"] if manager is None else manager.strip()
            new_pass = row["passengers"] if passengers is None else int(passengers or 0)
            new_dir = row["direction"] if direction is None else ((direction or "입고").strip() or "입고")
            self._conn.execute(
                """
                UPDATE weighings
                   SET second_weight=?, second_time=?, loss_pct=?, loss_kg=?, loss_weight=?,
                       net_weight=?, amount=?, unit_price=?, note=?, manager=?, passengers=?,
                       direction=?, status=?
                 WHERE id=?
                """,
                (float(second_weight), now_str(when), pct, lkg_in, loss_w,
                 net, amount, price, new_note, new_manager, new_pass, new_dir,
                 STATUS_DONE, record_id),
            )
            self._conn.commit()
            out = self._conn.execute("SELECT * FROM weighings WHERE id=?", (record_id,)).fetchone()
        return self._row_to_dict(out)

    @staticmethod
    def _calc_amount(net_weight: float, unit: str, price_unit: str, unit_price: float) -> int:
        """DB 호환용 내부 금액 계산 (화면·인쇄에는 쓰지 않는다). 단가 0이면 0."""
        price = float(unit_price or 0)
        if price == 0:
            return 0
        net_priced = convert_weight(float(net_weight), unit or "kg", price_unit or unit or "kg")
        return int((_to_decimal(net_priced) * _to_decimal(price)).quantize(
            Decimal("1"), rounding=ROUND_HALF_UP
        ))

    def update_record(self, record_id: int, **fields: Any) -> Dict[str, Any]:
        """허용된 필드만 고친다 (차량·거래처·품목·기사·현장·비고·감량·중량·단가 정정)."""
        allowed = {
            "vehicle_no", "customer", "item", "driver", "site", "note",
            "loss_pct", "loss_kg", "first_weight", "second_weight", "unit_price",
            "company_affil", "manager", "passengers", "direction", "seq_no",
        }
        updates = {k: v for k, v in fields.items() if k in allowed}
        if not updates:
            return self.get(record_id) or {}
        with self._lock:
            row = self._conn.execute("SELECT * FROM weighings WHERE id=?", (record_id,)).fetchone()
            if row is None:
                raise KeyError(f"weighing id {record_id} not found")
            sets = ", ".join(f"{k}=?" for k in updates)
            vals = list(updates.values())
            if row["status"] == STATUS_DONE:
                # 중량·감량·단가가 바뀌면 실중량/감량중량/금액 다시 계산
                w1 = float(updates.get("first_weight", row["first_weight"]))
                w2 = row["second_weight"]
                if w2 is None:
                    w2 = 0.0
                w2 = float(updates.get("second_weight", w2))
                if "loss_pct" in updates:
                    lkg = 0.0 if "loss_kg" not in updates else float(updates["loss_kg"] or 0)
                    pct_in = float(updates["loss_pct"] or 0)
                elif "loss_kg" in updates:
                    lkg = float(updates["loss_kg"] or 0)
                    pct_in = 0.0
                else:
                    lkg = float(row["loss_kg"] or 0)
                    pct_in = float(row["loss_pct"] or 0)
                price = float(updates.get("unit_price", row["unit_price"] or 0))
                base = calc_net_weight(w1, w2)
                loss_w, pct = calc_loss_pair(base, pct_in, lkg)
                net = max(0.0, round(base - loss_w, 3))
                amount = self._calc_amount(net, row["unit"], row["price_unit"], price)
                sets += ", loss_pct=?, loss_kg=?, loss_weight=?, net_weight=?, amount=?"
                vals.extend([pct, lkg, loss_w, net, amount])
            vals.append(record_id)
            self._conn.execute(f"UPDATE weighings SET {sets} WHERE id=?", vals)
            self._conn.commit()
            out = self._conn.execute("SELECT * FROM weighings WHERE id=?", (record_id,)).fetchone()
        return self._row_to_dict(out)

    def reopen_record(self, record_id: int) -> Dict[str, Any]:
        """완료(DONE) 기록을 1차 계량 대기(WAITING) 상태로 되돌린다 (2차->1차).

        2차 중량·2차 시각·실중량·금액을 지우고, 1차 중량은 그대로 둔다.
        """
        with self._lock:
            row = self._conn.execute("SELECT * FROM weighings WHERE id=?", (record_id,)).fetchone()
            if row is None:
                raise KeyError(f"weighing id {record_id} not found")
            if row["status"] != STATUS_DONE:
                raise ValueError(f"weighing id {record_id} is not DONE (status={row['status']})")
            self._conn.execute(
                """
                UPDATE weighings
                   SET status=?, second_weight=NULL, second_time=NULL,
                       net_weight=NULL, amount=NULL, single_shot=0, loss_weight=0,
                       loss_pct=0
                 WHERE id=?
                """,
                (STATUS_WAITING, record_id),
            )
            self._conn.commit()
            out = self._conn.execute("SELECT * FROM weighings WHERE id=?", (record_id,)).fetchone()
        return self._row_to_dict(out)

    def delete_record(self, record_id: int) -> bool:
        with self._lock:
            cur = self._conn.execute("DELETE FROM weighings WHERE id=?", (record_id,))
            self._conn.commit()
            return cur.rowcount > 0

    # ------------------------------------------------------------------ #
    # 조회
    # ------------------------------------------------------------------ #
    @staticmethod
    def _row_to_dict(row: sqlite3.Row) -> Dict[str, Any]:
        return {k: row[k] for k in row.keys()}

    def get(self, record_id: int) -> Optional[Dict[str, Any]]:
        with self._lock:
            row = self._conn.execute("SELECT * FROM weighings WHERE id=?", (record_id,)).fetchone()
        return self._row_to_dict(row) if row else None

    def get_by_weigh_no(self, weigh_no: str) -> Optional[Dict[str, Any]]:
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM weighings WHERE weigh_no=?", (weigh_no,)
            ).fetchone()
        return self._row_to_dict(row) if row else None

    def get_waiting(self) -> List[Dict[str, Any]]:
        """미출차 대기 목록 (최근 1차 계량 먼저)."""
        with self._lock:
            rows = self._conn.execute(
                "SELECT * FROM weighings WHERE status=? ORDER BY first_time DESC, id DESC",
                (STATUS_WAITING,),
            ).fetchall()
        return [self._row_to_dict(r) for r in rows]

    def find_waiting_by_vehicle(self, vehicle_no: str) -> Optional[Dict[str, Any]]:
        """차량번호로 미출차 기록 찾기 (가장 최근 1건)."""
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM weighings WHERE status=? AND vehicle_no=? "
                "ORDER BY first_time DESC, id DESC LIMIT 1",
                (STATUS_WAITING, vehicle_no.strip()),
            ).fetchone()
        return self._row_to_dict(row) if row else None

    @staticmethod
    def _like(value: str) -> str:
        # LIKE 와일드카드 이스케이프
        return "%" + value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

    def search(
        self,
        *,
        date_from: Optional[str] = None,
        date_to: Optional[str] = None,
        vehicle_no: Optional[str] = None,
        customer: Optional[str] = None,
        item: Optional[str] = None,
        status: Optional[str] = None,
        limit: Optional[int] = None,
    ) -> List[Dict[str, Any]]:
        """날짜 범위(YYYY-MM-DD, 양끝 포함)·차량번호·거래처·품목·상태 검색.

        날짜는 2차시각(DONE) 또는 1차시각(WAITING)을 기준으로 한다.
        """
        sql = ["SELECT * FROM weighings WHERE 1=1"]
        params: List[Any] = []
        day_expr = "substr(COALESCE(second_time, first_time), 1, 10)"
        if date_from:
            sql.append(f"AND {day_expr} >= ?")
            params.append(date_from[:10])
        if date_to:
            sql.append(f"AND {day_expr} <= ?")
            params.append(date_to[:10])
        if vehicle_no:
            sql.append("AND vehicle_no LIKE ? ESCAPE '\\'")
            params.append(self._like(vehicle_no.strip()))
        if customer:
            sql.append("AND customer LIKE ? ESCAPE '\\'")
            params.append(self._like(customer.strip()))
        if item:
            sql.append("AND item LIKE ? ESCAPE '\\'")
            params.append(self._like(item.strip()))
        if status:
            sql.append("AND status = ?")
            params.append(status)
        sql.append("ORDER BY COALESCE(second_time, first_time) DESC, id DESC")
        if limit:
            sql.append("LIMIT ?")
            params.append(int(limit))
        with self._lock:
            rows = self._conn.execute(" ".join(sql), params).fetchall()
        return [self._row_to_dict(r) for r in rows]

    def search_done(self, **kwargs: Any) -> List[Dict[str, Any]]:
        """완료(DONE) 건만 검색 (엑셀/합계용)."""
        kwargs["status"] = STATUS_DONE
        return self.search(**kwargs)

    # ------------------------------------------------------------------ #
    # 자동완성 목록
    # ------------------------------------------------------------------ #
    def _distinct_values(self, column: str, limit: int = 100) -> List[str]:
        if column not in ("vehicle_no", "customer", "item", "driver"):
            raise ValueError("invalid column")
        with self._lock:
            rows = self._conn.execute(
                f"SELECT {column} AS v, COUNT(*) AS c FROM weighings "
                f"WHERE {column} <> '' GROUP BY {column} ORDER BY c DESC, v ASC LIMIT ?",
                (int(limit),),
            ).fetchall()
        return [r["v"] for r in rows]

    def autocomplete_vehicle(self, limit: int = 100) -> List[str]:
        return self._distinct_values("vehicle_no", limit)

    def saved_vehicle_numbers(self) -> List[str]:
        """차량 번호 칸 클릭 드롭다운 목록.

        - 차량등록(vehicles)에 저장된 차량번호를 먼저(차량번호 순).
        - 이어서 과거 weighings 에 나온 차량번호를 (등장 빈도 높은 순, 최근 순)
          공백을 정리해 중복 없이 붙인다. 빈 값과 이미 들어간 번호는 뺀다.
        """
        out: List[str] = []
        seen = set()
        with self._lock:
            rows = self._conn.execute(
                "SELECT plate FROM vehicles ORDER BY plate ASC"
            ).fetchall()
            past = self._conn.execute(
                "SELECT TRIM(vehicle_no) AS v, COUNT(*) AS c, "
                "       MAX(COALESCE(second_time, first_time, created_at)) AS t "
                "  FROM weighings WHERE TRIM(vehicle_no) <> '' "
                " GROUP BY TRIM(vehicle_no) ORDER BY c DESC, t DESC, v ASC"
            ).fetchall()
        for r in rows:
            plate = str(r["plate"] or "").strip()
            if plate and plate not in seen:
                seen.add(plate)
                out.append(plate)
        for r in past:
            plate = str(r["v"] or "").strip()
            if plate and plate not in seen:
                seen.add(plate)
                out.append(plate)
        return out

    def latest_weighing_by_vehicle(self, plate: str) -> Optional[Dict[str, Any]]:
        """차량번호가 정확히 같은 가장 최근 계량 기록 (없으면 None)."""
        plate_s = (plate or "").strip()
        if not plate_s:
            return None
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM weighings WHERE TRIM(vehicle_no)=? "
                "ORDER BY COALESCE(second_time, first_time, created_at) DESC, id DESC LIMIT 1",
                (plate_s,),
            ).fetchone()
        return self._row_to_dict(row) if row else None

    def autocomplete_customer(self, limit: int = 100) -> List[str]:
        return self._distinct_values("customer", limit)

    def autocomplete_item(self, limit: int = 100) -> List[str]:
        return self._distinct_values("item", limit)

    def autocomplete_driver(self, limit: int = 100) -> List[str]:
        return self._distinct_values("driver", limit)

    # ------------------------------------------------------------------ #
    # 메인 화면 좌측 상단 패널: 빠른 선택 · 오늘 품목별 실중량 집계
    # ------------------------------------------------------------------ #
    def frequent_customers(self, limit: int = 6) -> List[str]:
        """빠른 선택 버튼용 — 계량 기록이 많은 순서의 거래처 (빈 값 제외)."""
        return self._distinct_values("customer", limit)

    def frequent_items(self, limit: int = 6) -> List[str]:
        """빠른 선택 버튼용 — 계량 기록이 많은 순서의 품목 (빈 값 제외)."""
        return self._distinct_values("item", limit)

    def today_item_summary(self, day: Optional[str] = None) -> List[Dict[str, Any]]:
        """하루(기본: 오늘) 완료(DONE) 계량을 품목별로 묶어 실중량(kg) 내림차순으로 돌려준다.

        반환: [{"item": 품목, "count": 건수, "net_weight": 실중량 합계(kg)} ...]
        - 계량일자 기준은 완료 내역·미니 박스와 같은 `COALESCE(second_time, first_time)` 날짜다.
          (1회 단발 계량도 second_time 이 저장되므로 오늘 완료에 포함된다)
        - 미출차(WAITING) 기록은 제외한다.
        - 단위가 t·g·lb 인 기록은 kg 으로 환산해 합산한다.
        - 실중량이 같으면 건수가 많은 품목, 그다음 이름(가나다) 순.
        - 품목이 빈 값("")인 기록은 item="" 인 한 줄로 묶는다 (표시 문구는 화면에서 붙인다).
        """
        day = (day or datetime.now().strftime("%Y-%m-%d"))[:10]
        with self._lock:
            rows = self._conn.execute(
                "SELECT item AS item, unit AS unit, COUNT(*) AS cnt, "
                "       SUM(COALESCE(net_weight, 0)) AS net "
                "  FROM weighings "
                " WHERE status = ? AND substr(COALESCE(second_time, first_time), 1, 10) = ? "
                " GROUP BY item, unit",
                (STATUS_DONE, day),
            ).fetchall()

        # 품목별로 단위를 kg 으로 환산해 합친다 (정확한 합을 위해 Decimal 사용)
        merged: Dict[str, Dict[str, Any]] = {}
        for r in rows:
            item = r["item"] if r["item"] is not None else ""
            unit = (r["unit"] or "kg").lower()
            net = _to_decimal(r["net"] or 0)
            try:
                net_kg = _to_decimal(convert_weight(float(net), unit, "kg"))
            except ValueError:
                net_kg = net
            slot = merged.setdefault(item, {"count": 0, "net": Decimal("0")})
            slot["count"] += int(r["cnt"] or 0)
            slot["net"] += net_kg

        out: List[Dict[str, Any]] = []
        for item, slot in merged.items():
            net_val = float(slot["net"].quantize(Decimal("0.001"), rounding=ROUND_HALF_UP))
            out.append({"item": item, "count": int(slot["count"]), "net_weight": net_val})
        out.sort(key=lambda x: (-x["net_weight"], -x["count"], x["item"]))
        return out

    @staticmethod
    def item_summary_totals(rows: Iterable[Dict[str, Any]]) -> Dict[str, Any]:
        """품목별 집계 목록의 총합계 (총 건수, 총 실중량 kg)."""
        count = 0
        net = Decimal("0")
        for r in rows:
            count += int(r.get("count") or 0)
            net += _to_decimal(r.get("net_weight") or 0)
        net_val = float(net.quantize(Decimal("0.001"), rounding=ROUND_HALF_UP))
        return {"count": count, "net_weight": net_val}

    # ------------------------------------------------------------------ #
    # 집계
    # ------------------------------------------------------------------ #
    def totals(self, records: Iterable[Dict[str, Any]]) -> Dict[str, float]:
        """검색 결과의 합계 (건수, 실중량 합, 금액 합)."""
        count = 0
        net = Decimal("0")
        amount = Decimal("0")
        for r in records:
            count += 1
            if r.get("net_weight") is not None:
                net += _to_decimal(r["net_weight"])
            if r.get("amount") is not None:
                amount += _to_decimal(r["amount"])
        return {"count": count, "net_weight": float(net), "amount": int(amount)}

    def count_waiting(self) -> int:
        with self._lock:
            row = self._conn.execute(
                "SELECT COUNT(*) AS c FROM weighings WHERE status=?", (STATUS_WAITING,)
            ).fetchone()
        return int(row["c"])

    # ------------------------------------------------------------------ #
    # 차량등록 (vehicles) — 기본 차량번호·소속회사·거래처·품명·운전자·공차중량
    # ------------------------------------------------------------------ #
    def list_vehicles(self, keyword: str = "") -> List[Dict[str, Any]]:
        """등록 차량 목록 (차량번호 순). keyword 가 있으면 차량번호·회사·거래처·품명·운전자 검색."""
        sql = "SELECT * FROM vehicles"
        params: List[Any] = []
        kw = (keyword or "").strip()
        if kw:
            like = self._like(kw)
            sql += (
                " WHERE plate LIKE ? ESCAPE '\\' OR company_affil LIKE ? ESCAPE '\\'"
                " OR customer LIKE ? ESCAPE '\\' OR item LIKE ? ESCAPE '\\'"
                " OR driver LIKE ? ESCAPE '\\'"
            )
            params = [like] * 5
        sql += " ORDER BY plate ASC"
        with self._lock:
            rows = self._conn.execute(sql, params).fetchall()
        return [self._row_to_dict(r) for r in rows]

    def get_vehicle(self, plate: str) -> Optional[Dict[str, Any]]:
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM vehicles WHERE plate=?", ((plate or "").strip(),)
            ).fetchone()
        return self._row_to_dict(row) if row else None

    def get_vehicle_or_latest(self, plate: str) -> Optional[Dict[str, Any]]:
        """차량등록(vehicles) 정보, 없으면 같은 차량번호의 가장 최근 계량 기록."""
        return self.get_vehicle(plate) or self.latest_weighing_by_vehicle(plate)

    def save_vehicle(
        self,
        plate: str,
        *,
        company_affil: str = "",
        customer: str = "",
        item: str = "",
        driver: str = "",
        manager: str = "",
        tare_weight: float = 0.0,
        passengers: int = 0,
        direction: str = "입고",
        note: str = "",
        when: Optional[datetime] = None,
    ) -> Dict[str, Any]:
        """차량을 등록하거나(같은 차량번호면) 내용을 갱신한다."""
        plate_s = (plate or "").strip()
        if not plate_s:
            raise ValueError("차량번호가 비어 있습니다")
        ts = now_str(when)
        with self._lock:
            self._conn.execute(
                """
                INSERT INTO vehicles
                    (plate, company_affil, customer, item, driver, manager,
                     tare_weight, passengers, direction, note, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(plate) DO UPDATE SET
                    company_affil=excluded.company_affil, customer=excluded.customer,
                    item=excluded.item, driver=excluded.driver, manager=excluded.manager,
                    tare_weight=excluded.tare_weight, passengers=excluded.passengers,
                    direction=excluded.direction, note=excluded.note,
                    updated_at=excluded.updated_at
                """,
                (
                    plate_s, company_affil.strip(), customer.strip(), item.strip(),
                    driver.strip(), manager.strip(), float(tare_weight or 0),
                    int(passengers or 0), (direction or "입고").strip() or "입고",
                    note.strip(), ts,
                ),
            )
            self._conn.commit()
            row = self._conn.execute(
                "SELECT * FROM vehicles WHERE plate=?", (plate_s,)
            ).fetchone()
        return self._row_to_dict(row)

    def delete_vehicle(self, plate: str) -> bool:
        with self._lock:
            cur = self._conn.execute(
                "DELETE FROM vehicles WHERE plate=?", ((plate or "").strip(),)
            )
            self._conn.commit()
            return cur.rowcount > 0

    def autocomplete_manager(self, limit: int = 100) -> List[str]:
        """담당자 콤보 채움용 — 계량 기록과 차량등록에 나온 담당자 이름."""
        with self._lock:
            rows = self._conn.execute(
                "SELECT manager AS v, COUNT(*) AS c FROM weighings "
                "WHERE manager <> '' GROUP BY manager ORDER BY c DESC, v ASC LIMIT ?",
                (int(limit),),
            ).fetchall()
            vals = [r["v"] for r in rows]
            rows2 = self._conn.execute(
                "SELECT DISTINCT manager FROM vehicles WHERE manager <> '' ORDER BY manager LIMIT ?",
                (int(limit),),
            ).fetchall()
        for r in rows2:
            if r[0] not in vals:
                vals.append(r[0])
        return vals


__all__ = [
    "Database", "DEFAULT_SETTINGS", "STATUS_WAITING", "STATUS_DONE",
    "calc_net_weight", "calc_loss_weight", "calc_final_net", "calc_net_amount",
    "calc_loss_pair", "convert_weight", "now_str", "UNIT_TO_KG",
]
