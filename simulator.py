# -*- coding: utf-8 -*-
"""CAS CI-200 계근대 시뮬레이터.

실제 인디케이터(CI-200)와 COM 포트 없이 프로그램을 시험할 수 있도록
같은 22바이트 CAS 프레임을 만들어 스트리밍한다.

기본 동작
---------
    sim = Simulator(on_frame=print)
    sim.start()
    sim.truck_enter(25000)   # 25톤 트럭 진입: 서서히 올라갔다 안정(ST)
    ...
    sim.stop()

상태를 직접 흉내 내려면
    sim.set_status("US")     # 불안정 고정
    sim.set_status("OL")     # 과부하
    sim.zero()               # 영점
"""

from __future__ import annotations

import random
import threading
import time
from decimal import Decimal, ROUND_HALF_UP
from typing import Callable, Optional

from ci200_protocol import CI200Frame, build_lamp, encode_ci200_frame, parse_frame


class Simulator:
    """CI-200 인디케이터 흉내내기.

    Parameters
    ----------
    on_frame : Callable[[CI200Frame], None]
        프레임이 만들어질 때마다 전달 (SerialReader 와 같은 콜백 모양).
    on_status : Callable[[str, str], None]
        상태 메시지 콜백.
    device_id : int
        F26 Device ID (0~99). 44 나 10 으로 두면 그 바이트가 그대로 실린다.
    unit : str
        'kg' 또는 't'
    rate_hz : float
        초당 프레임 수 (실제 CI-200 은 표시 갱신에 맞춰 초당 수십 프레임).
    decimals : int
        표시 소수 자리수 (1 -> 0.1 kg 단위)
    jitter : float
        안정 상태에서의 미세 진동 폭 (kg). 기본 0.0 (깨끗한 값).
    """

    def __init__(
        self,
        on_frame: Optional[Callable[[CI200Frame], None]] = None,
        on_status: Optional[Callable[[str, str], None]] = None,
        *,
        device_id: int = 0,
        unit: str = "kg",
        rate_hz: float = 20.0,
        decimals: int = 1,
        jitter: float = 0.0,
        truck_duration: float = 3.0,
    ):
        self.on_frame = on_frame
        self.on_status = on_status
        self.device_id = int(device_id)
        self.unit = unit
        self.interval = 1.0 / max(1.0, float(rate_hz))
        self.decimals = int(decimals)
        self.jitter = float(jitter)
        self.truck_duration = float(truck_duration)

        self._lock = threading.Lock()
        self._thread: Optional[threading.Thread] = None
        self._stop_event = threading.Event()
        self._rng = random.Random(200)

        # 상태 변수
        self._current = 0.0        # 지금 표시 중인 무게 (kg)
        self._start = 0.0          # 이동 시작 무게
        self._target = 0.0         # 목표 무게
        self._move_elapsed = 0.0
        self._move_duration = 0.0  # 0 이면 이동 없음
        self._forced_status: Optional[str] = None   # "US" | "OL" 강제
        self._overload_value: Optional[str] = "--------"
        self._mode = "GS"
        self._frames_sent = 0

    # ------------------------------------------------------------------ #
    # 상태 제어
    # ------------------------------------------------------------------ #
    @property
    def is_running(self) -> bool:
        return self._thread is not None and self._thread.is_alive()

    @property
    def is_connected(self) -> bool:
        return self.is_running

    @property
    def current_weight(self) -> float:
        with self._lock:
            return self._current

    @property
    def target_weight(self) -> float:
        with self._lock:
            return self._target

    @property
    def frames_sent(self) -> int:
        return self._frames_sent

    def start(self) -> None:
        if self.is_running:
            return
        self._stop_event.clear()
        self._thread = threading.Thread(target=self._run, name="CI200Simulator", daemon=True)
        self._thread.start()
        self._emit_status("connected", f"시뮬레이터 동작 중 (Device ID {self.device_id})")

    def stop(self, timeout: float = 2.0) -> None:
        self._stop_event.set()
        t = self._thread
        if t is not None:
            t.join(timeout=timeout)
        self._thread = None
        self._emit_status("disconnected", "시뮬레이터 중지")

    def _emit_status(self, state: str, message: str = "") -> None:
        if self.on_status:
            try:
                self.on_status(state, message)
            except Exception:
                pass

    # ---- 무게 시나리오 --------------------------------------------------
    def zero(self, duration: float = 0.0) -> None:
        """영점으로 되돌린다."""
        with self._lock:
            self._forced_status = None
            self._begin_move_locked(0.0, duration)

    def set_target(self, weight: float, duration: Optional[float] = None) -> None:
        """목표 무게로 이동한다. duration 초에 걸쳐 서서히 도달."""
        with self._lock:
            self._forced_status = None
            if duration is None:
                duration = 0.0 if abs(weight - self._current) < 0.05 else self.truck_duration
            self._begin_move_locked(float(weight), float(duration))

    def truck_enter(self, weight: float, duration: Optional[float] = None) -> None:
        """차량 진입: 0 에서 목표 무게까지 서서히 올라갔다가 안정(ST)된다."""
        self.set_target(weight, duration if duration is not None else self.truck_duration)

    def truck_leave(self, duration: Optional[float] = None) -> None:
        """차량 출차: 0 으로 내려간다."""
        self.set_target(0.0, duration if duration is not None else self.truck_duration)

    def set_status(self, status: Optional[str]) -> None:
        """상태 강제: 'US'(불안정) / 'OL'(과부하) / None(자동)."""
        if status not in (None, "US", "OL", "ST"):
            raise ValueError("status must be one of None, 'US', 'OL', 'ST'")
        with self._lock:
            self._forced_status = status

    def overload(self, on: bool = True) -> None:
        self.set_status("OL" if on else None)

    def set_mode(self, mode: str) -> None:
        if mode not in ("GS", "NT"):
            raise ValueError("mode must be GS or NT")
        with self._lock:
            self._mode = mode

    def _begin_move_locked(self, target: float, duration: float) -> None:
        self._start = self._current
        self._target = target
        if duration <= 0:
            self._current = target
            self._move_duration = 0.0
            self._move_elapsed = 0.0
        else:
            self._move_duration = duration
            self._move_elapsed = 0.0

    # ------------------------------------------------------------------ #
    # 프레임 생성
    # ------------------------------------------------------------------ #
    def _quantize(self, value: float) -> Decimal:
        q = Decimal(1).scaleb(-self.decimals)
        return Decimal(str(value)).quantize(q, rounding=ROUND_HALF_UP)

    def make_frame(self) -> CI200Frame:
        """현재 상태로부터 다음 프레임을 만들고 상태를 진행시킨다."""
        with self._lock:
            dt = self.interval
            moving = self._move_duration > 0.0
            if moving:
                self._move_elapsed += dt
                t = min(1.0, self._move_elapsed / self._move_duration)
                # ease-out: 처음엔 빠르게, 끝에서 부드럽게
                eased = 1.0 - (1.0 - t) ** 2
                self._current = self._start + (self._target - self._start) * eased
                if t >= 1.0:
                    self._current = self._target
                    self._move_duration = 0.0
                    self._move_elapsed = 0.0
                    moving = False
            else:
                moving = False

            forced = self._forced_status
            status = "ST"
            if forced == "OL":
                status = "OL"
            elif forced == "US" or moving:
                status = "US"

            mode = self._mode
            weight = self._current
            if status != "OL" and self.jitter > 0 and status == "ST":
                weight += self._rng.uniform(-self.jitter, self.jitter)

            if status == "OL":
                weight_text = self._overload_value or "--------"
                q_weight = None
            else:
                q_weight = self._quantize(weight)
                weight_text = None

            stable = status == "ST"
            zero = status != "OL" and abs(weight) < 0.05
            lamp = build_lamp(
                stable=stable,
                gross=(mode == "GS"),
                printer=False,
                tare=False,
                zero=zero,
            )

        if status == "OL":
            raw = encode_ci200_frame(
                weight_text, status="OL", mode=mode,
                device_id=self.device_id, unit=self.unit, lamp=lamp,
            )
        else:
            raw = encode_ci200_frame(
                q_weight, status=status, mode=mode,
                device_id=self.device_id, unit=self.unit, lamp=lamp,
            )
        frame = parse_frame(raw[:-2])
        self._frames_sent += 1
        return frame

    def _run(self) -> None:
        next_t = time.monotonic()
        while not self._stop_event.is_set():
            frame = self.make_frame()
            if self.on_frame:
                try:
                    self.on_frame(frame)
                except Exception:
                    pass
            next_t += self.interval
            delay = next_t - time.monotonic()
            if delay < 0:
                next_t = time.monotonic()
                delay = 0
            self._stop_event.wait(delay)


__all__ = ["Simulator"]
