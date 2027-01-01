# -*- coding: utf-8 -*-
"""CAS CI-200 (계근대용 인디케이터) RS-232C 프로토콜 파서 / 인코더 / 시리얼 리더.

22바이트 CAS 프레임 (공장 기본값 F30=0, F31=1, 9600 8N1)
-------------------------------------------------------------
바이트 위치(0-based):

    0..1   상태        "ST"(안정) / "US"(불안정) / "OL"(과부하)
    2      ',' (0x2C)
    3..4   모드        "GS"(총중량) / "NT"(순중량)
    5      ',' (0x2C)
    6      Device ID   ★ 1바이트 RAW 바이너리 (F26 값 0~99, 예: 44 -> 0x2C ',')
    7      Lamp Status ★ 1바이트 RAW (bit7=1 고정, bit6=Stable, bit5=0 고정,
                         bit4=Hold, bit3=Printer, bit2=Gross, bit1=Tare, bit0=Zero)
    8      ',' (0x2C)
    9..16  무게        ASCII 8바이트, 공백 패딩 (예: '     0.0', '   12450', '   -135 ')
    17     공백        (무게와 단위 사이 구분자)
    18..19 단위        ASCII 2바이트 (예: 'kg', 't ')
    20..21 CR LF       (0x0D 0x0A)

★ 주의사항
  - Device ID 는 사람이 읽는 글자가 아니라 **원시 1바이트**다. F26 을 44 로 두면
    0x2C(쉼표)가, 10 이면 0x0A(LF)가 들어온다. 그래서 `split(b',')` 나
    `splitlines()` 로 프레이밍하면 절대 안 된다.
  - 오직 **CR LF(0x0D 0x0A) 쌍**으로만 프레임을 가르고, 나눈 뒤에는
    **고정 바이트 인덱스 슬라이싱**으로 각 필드를 읽는다.
  - 프레임 길이는 정확히 22바이트. (일부 저울/문서처럼 단위 앞 공백이 빠진
    21바이트 프레임도 구조가 맞으면 받아 준다 - ALLOW_21_BYTE=True)
"""

from __future__ import annotations

import os
import threading
import time
from dataclasses import dataclass, field
from decimal import Decimal, InvalidOperation
from typing import Callable, Iterable, List, Optional, Sequence

# --------------------------------------------------------------------------- #
# 상수
# --------------------------------------------------------------------------- #
FRAME_LENGTH = 22           # 표준 22바이트 CAS 프레임
MIN_FRAME_LENGTH = 21       # 단위 앞 공백이 빠진 변형(문서상 예시) 허용 길이
CR = 0x0D
LF = 0x0A

VALID_STATUS = ("ST", "US", "OL")
VALID_MODES = ("GS", "NT")
VALID_UNITS = ("kg", "g", "t", "lb", "oz")

# Lamp Status 바이트 비트 마스크
LAMP_FIXED_7 = 0x80         # bit7: 항상 1
LAMP_STABLE = 0x40          # bit6: 안정
LAMP_FIXED_5 = 0x20         # bit5: 항상 0
LAMP_HOLD = 0x10            # bit4: 홀드
LAMP_PRINTER = 0x08         # bit3: 프린터 출력 중
LAMP_GROSS = 0x04           # bit2: 총중량(수동서 상충 주의 - mode 헤더를 신뢰)
LAMP_TARE = 0x02            # bit1: 풍皮(Tare)
LAMP_ZERO = 0x01            # bit0: 영점

# CI-200 공장 기본값 (README 의 F26~F31 셋팅표와 동일)
DEFAULT_BAUDRATE = 9600
DEFAULT_DEVICE_ID = 0x00
DEFAULT_UNIT = "kg"

# F28 보드레이트 표
BAUDRATE_TABLE = {
    0: 600, 1: 1200, 2: 2400, 3: 4800, 4: 9600,
    5: 19200, 6: 38400, 7: 57600, 8: 115200,
}


class FrameError(ValueError):
    """CI-200 프레임 구조가 올바르지 않을 때."""


# --------------------------------------------------------------------------- #
# 데이터 모델
# --------------------------------------------------------------------------- #
@dataclass
class CI200Frame:
    """CI-200 22바이트 프레임 하나를 해석한 결과."""

    status: str                 # "ST" | "US" | "OL"
    mode: str                   # "GS" | "NT"
    device_id: int              # 0..255 (F26 설정값, 원시 바이트)
    lamp: int                   # Lamp Status 원시 바이트
    weight_text: str            # 무게 원문 8바이트 (예: '     0.0')
    unit: str                   # 'kg', 't' 등
    weight: Optional[Decimal]   # 숫자로 바꾼 무게 (OL 등 숫자가 아니면 None)
    stable: bool = False
    hold: bool = False
    printer: bool = False
    gross_lamp: bool = False
    tare_lamp: bool = False
    zero_lamp: bool = False
    lamp_valid: bool = False    # 고정 비트(bit7=1, bit5=0)가 정상인지
    raw: bytes = field(default=b"", repr=False)

    # ---- 편의 속성 ----------------------------------------------------
    @property
    def is_stable(self) -> bool:
        return self.status == "ST"

    @property
    def is_unstable(self) -> bool:
        return self.status == "US"

    @property
    def is_overload(self) -> bool:
        return self.status == "OL"

    @property
    def is_gross(self) -> bool:
        return self.mode == "GS"

    @property
    def weight_kg(self) -> Optional[Decimal]:
        """단위를 kg 로 환산한 값 (t 이면 x1000). 환산 불가면 None."""
        if self.weight is None:
            return None
        factor = {"t": Decimal("1000"), "kg": Decimal("1"), "g": Decimal("0.001")}.get(self.unit)
        if factor is None:
            return None
        return self.weight * factor

    def formatted_weight(self, digits: int = 1) -> str:
        """화면 표시용 문자열."""
        if self.weight is None:
            return "--"
        q = Decimal(1).scaleb(-digits)
        return f"{self.weight.quantize(q):,f}"

    def summary(self) -> str:
        w = "OL" if self.weight is None else f"{self.weight} {self.unit}"
        return f"{self.status}/{self.mode} ID={self.device_id} {w} (lamp=0x{self.lamp:02X})"


# --------------------------------------------------------------------------- #
# Lamp Status 해석
# --------------------------------------------------------------------------- #
def decode_lamp(lamp: int) -> dict:
    """Lamp Status 바이트를 플래그 사전으로 푼다."""
    lamp &= 0xFF
    return {
        "valid": (lamp & LAMP_FIXED_7) != 0 and (lamp & LAMP_FIXED_5) == 0,
        "stable": bool(lamp & LAMP_STABLE),
        "hold": bool(lamp & LAMP_HOLD),
        "printer": bool(lamp & LAMP_PRINTER),
        "gross_lamp": bool(lamp & LAMP_GROSS),
        "tare_lamp": bool(lamp & LAMP_TARE),
        "zero_lamp": bool(lamp & LAMP_ZERO),
    }


def build_lamp(stable: bool = False, gross: bool = False, hold: bool = False,
               printer: bool = False, tare: bool = False, zero: bool = False) -> int:
    """플래그로 Lamp Status 바이트를 만든다 (고정 비트 bit7=1, bit5=0 자동)."""
    lamp = LAMP_FIXED_7
    if stable:
        lamp |= LAMP_STABLE
    if hold:
        lamp |= LAMP_HOLD
    if printer:
        lamp |= LAMP_PRINTER
    if gross:
        lamp |= LAMP_GROSS
    if tare:
        lamp |= LAMP_TARE
    if zero:
        lamp |= LAMP_ZERO
    return lamp


# --------------------------------------------------------------------------- #
# 프레임 인코더 (시뮬레이터 / 테스트 / 장비 점검용)
# --------------------------------------------------------------------------- #
def encode_ci200_frame(
    weight,
    status: str = "ST",
    mode: str = "GS",
    device_id: int = DEFAULT_DEVICE_ID,
    unit: str = DEFAULT_UNIT,
    lamp: Optional[int] = None,
    *,
    stable: Optional[bool] = None,
    hold: bool = False,
    printer: bool = False,
    tare: bool = False,
    zero: Optional[bool] = None,
    terminator: bytes = b"\r\n",
) -> bytes:
    """CI-200 22바이트 프레임을 만든다.

    weight : 숫자(float/int/Decimal) 또는 이미 8바이트로 맞춘 문자열.
             숫자면 '     0.0' 처럼 공백 패딩 우측정렬 ASCII 8바이트로 변환.
             OL(과부하)일 때는 '--------' 같은 문자열을 그대로 넘기면 된다.
    lamp   : 직접 지정하면 그 값을 쓰고, 없으면 status/mode/flags 로 자동 구성.
    """
    status = status.upper()
    mode = mode.upper()
    if status not in VALID_STATUS:
        raise ValueError(f"unknown status: {status!r}")
    if mode not in VALID_MODES:
        raise ValueError(f"unknown mode: {mode!r}")
    if not 0 <= int(device_id) <= 255:
        raise ValueError("device_id must be 1 raw byte (0..255)")

    unit_str = str(unit)
    if len(unit_str) > 2:
        raise ValueError("unit must be at most 2 characters")

    weight_bytes = _format_weight_field(weight)

    if lamp is None:
        if stable is None:
            stable = status == "ST"
        if zero is None:
            zero = weight_bytes == "     0.0" or weight_bytes == "       0"
        lamp = build_lamp(
            stable=bool(stable), gross=(mode == "GS"), hold=hold,
            printer=printer, tare=tare, zero=bool(zero),
        )

    # 단위 2바이트: 왼쪽 공백 패딩 (예: 'kg' -> 'kg', 't' -> ' t')
    unit_field = unit_str.rjust(2).encode("ascii")[:2]

    head = f"{status},{mode},".encode("ascii")                  # 6 bytes [0:6]
    frame = (
        head
        + bytes([int(device_id) & 0xFF])                       # [6] Device ID
        + bytes([int(lamp) & 0xFF])                            # [7] Lamp
        + b","                                                 # [8]
        + weight_bytes                                         # [9:17] 8 bytes
        + b" "                                                 # [17]
        + unit_field                                           # [18:20] 2 bytes
        + terminator                                           # [20:22] CR LF
    )
    if len(frame) != FRAME_LENGTH:
        raise FrameError(f"encoded frame length {len(frame)} != {FRAME_LENGTH}")
    return frame


def _format_weight_field(weight) -> bytes:
    """무게를 8바이트 ASCII 필드로 만든다 (우측정렬, 공백 패딩)."""
    if isinstance(weight, (bytes, bytearray)):
        raw = bytes(weight)
        if len(raw) != 8:
            raise ValueError("weight bytes must be exactly 8 bytes")
        return raw
    if isinstance(weight, str):
        if len(weight) == 8:
            raw = weight.encode("ascii")
            return raw
        s = weight
    else:
        # 숫자 -> 문자열 (소수점 유지, 불필요한 0 제거)
        try:
            d = Decimal(str(weight))
        except InvalidOperation as exc:  # pragma: no cover
            raise ValueError(f"bad weight: {weight!r}") from exc
        s = format(d.normalize(), "f")
        if "." in s:
            # 소수점 아래가 사라진 경우를 대비해 최소 한 자리는 남긴다
            pass
    if len(s) > 8:
        raise ValueError(f"weight {s!r} does not fit in 8 bytes")
    return s.rjust(8).encode("ascii")


# --------------------------------------------------------------------------- #
# 프레임 파서
# --------------------------------------------------------------------------- #
def parse_frame(frame: bytes, strict: bool = False) -> CI200Frame:
    """22바이트 CI-200 프레임 1개를 고정 위치 슬라이싱으로 해석한다.

    - `split` 을 쓰지 않는다. Device ID 가 0x2C(',') 나 0x0A(LF) 여도
      바이트 인덱스가 밀리지 않는다.
    - strict=True 이면 정확히 22바이트만 받는다.
    """
    if not isinstance(frame, (bytes, bytearray, memoryview)):
        raise FrameError("frame must be bytes")
    frame = bytes(frame)

    # 끝의 CR LF 는 프레이밍 단계에서 이미 잘려 있을 수도, 붙어 있을 수도 있다.
    if frame.endswith(b"\r\n"):
        frame = frame[:-2]

    if strict and len(frame) != FRAME_LENGTH - 2:
        raise FrameError(f"strict: frame length {len(frame)}+2 != 22")
    if len(frame) < MIN_FRAME_LENGTH - 2 or len(frame) > FRAME_LENGTH - 2:
        raise FrameError(f"unexpected frame length: {len(frame) + 2} bytes")

    # [0:2] 상태, [3:5] 모드 — 구조 확인 (쉼표 위치도 확인)
    try:
        status = frame[0:2].decode("ascii")
        mode = frame[3:5].decode("ascii")
    except UnicodeDecodeError as exc:
        raise FrameError("non-ascii header") from exc
    if status not in VALID_STATUS:
        raise FrameError(f"bad status header: {status!r}")
    if mode not in VALID_MODES:
        raise FrameError(f"bad mode header: {mode!r}")
    if frame[2:3] != b"," or frame[5:6] != b",":
        raise FrameError("missing comma separators in header")

    device_id = frame[6]                      # [6] RAW Device ID
    lamp = frame[7]                           # [7] RAW Lamp Status
    if frame[8:9] != b",":
        raise FrameError("missing comma after lamp byte")

    weight_field = frame[9:17]                # [9:17] 무게 8바이트
    unit_field = frame[17:19]                 # 21바이트 변형: [17:19] 가 단위
    if len(frame) == FRAME_LENGTH - 2:
        # 표준 22바이트: [17]=공백 구분자, [18:20]=단위
        unit_field = frame[18:20]
        sep = frame[17:18]
        if sep != b" " and not unit_field.startswith(b" "):
            # 17번째가 공백이 아니면 단위가 [17:19] 일 수도 있게 허용
            unit_field = frame[17:19]

    try:
        weight_text = weight_field.decode("ascii")
        unit = unit_field.decode("ascii").strip().lower()
    except UnicodeDecodeError as exc:
        raise FrameError("non-ascii weight/unit field") from exc

    if unit not in VALID_UNITS:
        # 단위가 비었거나 이상하면 kg 로 두지 않고 프레임 오류로 본다
        raise FrameError(f"bad unit field: {unit_field!r}")

    weight: Optional[Decimal]
    try:
        t = weight_text.strip()
        if t == "" or set(t) <= {"-"}:
            weight = None
        else:
            weight = Decimal(t)
    except InvalidOperation:
        weight = None

    if status == "OL":
        # 과부하 프레임의 숫자(또는 '------')는 유효한 무게가 아니다.
        weight = None

    flags = decode_lamp(lamp)
    return CI200Frame(
        status=status,
        mode=mode,
        device_id=device_id,
        lamp=lamp,
        weight_text=weight_text,
        unit=unit,
        weight=weight,
        stable=flags["stable"],
        hold=flags["hold"],
        printer=flags["printer"],
        gross_lamp=flags["gross_lamp"],
        tare_lamp=flags["tare_lamp"],
        zero_lamp=flags["zero_lamp"],
        lamp_valid=flags["valid"],
        raw=frame + b"\r\n",
    )


def try_parse_frame(frame: bytes, strict: bool = False) -> Optional[CI200Frame]:
    """파싱 실패 시 예외 대신 None."""
    try:
        return parse_frame(frame, strict=strict)
    except FrameError:
        return None


# --------------------------------------------------------------------------- #
# 스트림 버퍼 (분할 수신 / 오류 프레임 재동기화)
# --------------------------------------------------------------------------- #
class FrameBuffer:
    """시리얼로 조각조각 들어오는 바이트를 모아 CR LF 쌍으로만 프레임을 가른다.

    - `feed(data)` 로 바이트를 넣으면 완성된 프레임(CR LF 제외) 리스트를 돌려준다.
    - `split(b',')`, `splitlines()` 를 쓰지 않는다. Device ID 가 0x2C/0x0A 여도
      그대로 22바이트가 보존된다.
    - 깨진 프레임이 끼어들면 다음 상태 헤더(ST,/US,/OL,) 부터 다시 잡는다.
    """

    def __init__(self, strict_length: bool = False, max_buffer: int = 4096):
        self._buf = bytearray()
        self.strict_length = strict_length
        self.max_buffer = max_buffer
        self.error_count = 0
        self.last_error: Optional[str] = None

    @property
    def pending(self) -> bytes:
        return bytes(self._buf)

    def clear(self) -> None:
        self._buf.clear()

    # -- 내부 -----------------------------------------------------------
    @staticmethod
    def _looks_like_valid(frame: bytes, strict: bool = False) -> bool:
        return try_parse_frame(frame, strict=strict) is not None

    def _resync(self) -> None:
        """버퍼 앞쪽의 쓰레기 바이트를 버리고 다음 헤더를 찾는다."""
        positions = [
            p for p in (self._buf.find(b"ST,"), self._buf.find(b"US,"),
                        self._buf.find(b"OL,"))
            if p != -1
        ]
        if positions:
            p = min(positions)
            if p > 0:
                del self._buf[:p]
        else:
            # 헤더가 아예 없으면 마지막 3바이트(다음 헤더가 걸쳐 있을 수 있음)만 남긴다
            if len(self._buf) > 3:
                del self._buf[:-3]

    def feed(self, data: bytes) -> List[bytes]:
        if not data:
            return []
        self._buf.extend(data)
        frames: List[bytes] = []

        while True:
            idx = self._buf.find(b"\r\n")
            if idx == -1:
                break

            candidate = bytes(self._buf[:idx])   # CR LF 제외한 프레임 본문
            del self._buf[:idx + 2]

            if self._looks_like_valid(candidate, self.strict_length):
                frames.append(candidate)
                continue

            # --- 깨진 후보: 버퍼가 너무 길거나, 앞에 쓰레기가 섞였거나,
            #     OR 헤더는 맞는데 길이가 안 맞는 경우 -> 살릴 수 있는 조각 찾기
            self.error_count += 1
            self.last_error = f"invalid candidate ({len(candidate)} bytes)"

            # 후보 안에 상태 헤더가 뒤쪽에 또 있으면 그 위치부터 다시 본다
            nxt = -1
            for marker in (b"ST,", b"US,", b"OL,"):
                p = candidate.find(marker, 1)
                if p != -1 and (nxt == -1 or p < nxt):
                    nxt = p
            if nxt != -1:
                # 남은 조각 + 이미 지나간 뒤쪽 버퍼를 합쳐 다시 시도
                rest = candidate[nxt:] + b"\r\n" + bytes(self._buf)
                self._buf[:] = rest
                continue

            if candidate[:3] in (b"ST,", b"US,", b"OL,"):
                # 헤더는 맞는데 길이/내용이 깨짐 -> 이 후보는 버린다
                continue

            # 쓰레기 뭉치: 다음 헤더가 뒤 버퍼에 있는지 본다
            self._resync()
            if b"\r\n" not in self._buf:
                break

        # 오래된 쓰레기로 버퍼가 비대해지지 않게
        if len(self._buf) > self.max_buffer:
            keep = self._buf[-FRAME_LENGTH:]
            self._buf[:] = keep
            self.error_count += 1
            self.last_error = "buffer overflow"

        return frames

    def feed_parsed(self, data: bytes) -> List[CI200Frame]:
        out = []
        for f in self.feed(data):
            parsed = try_parse_frame(f, self.strict_length)
            if parsed is not None:
                out.append(parsed)
        return out


# --------------------------------------------------------------------------- #
# 시리얼 리더 (실제 COM 포트)
# --------------------------------------------------------------------------- #
def list_serial_ports() -> List[str]:
    """현재 PC 에서 열 수 있는 시리얼 포트 이름 목록 (Windows: COM1..)."""
    try:
        from serial.tools import list_ports
        return [p.device for p in list_ports.comports()]
    except Exception:
        return []


class SerialReader:
    """COM 포트를 백그라운드 스레드에서 읽어 CI200Frame 을 콜백으로 전달.

    - on_frame(frame: CI200Frame), on_status(state: str, message: str) 콜백
    - 포트가 뽑히거나 오류가 나면 자동 재연결 (reconnect_delay 초 간격)
    - 22바이트 프레임 버퍼링은 FrameBuffer 가 담당 (분할 수신 OK)
    - transport_factory 를 주입하면 테스트에서 가짜 포트로 대체 가능
    """

    def __init__(
        self,
        port: str,
        baudrate: int = DEFAULT_BAUDRATE,
        on_frame: Optional[Callable[[CI200Frame], None]] = None,
        on_status: Optional[Callable[[str, str], None]] = None,
        *,
        bytesize: int = 8,
        parity: str = "N",
        stopbits: int = 1,
        timeout: float = 0.2,
        reconnect_delay: float = 2.0,
        auto_reconnect: bool = True,
        transport_factory: Optional[Callable[[], object]] = None,
        read_size: int = 256,
    ):
        self.port = port
        self.baudrate = int(baudrate)
        self.on_frame = on_frame
        self.on_status = on_status
        self.bytesize = bytesize
        self.parity = parity
        self.stopbits = stopbits
        self.timeout = timeout
        self.reconnect_delay = reconnect_delay
        self.auto_reconnect = auto_reconnect
        self.transport_factory = transport_factory
        self.read_size = read_size

        self.buffer = FrameBuffer()
        self._thread: Optional[threading.Thread] = None
        self._stop_event = threading.Event()
        self._lock = threading.Lock()
        self._connected = False
        self._transport = None
        self.frames_received = 0
        self.reconnects = 0

    # ---- 상태 ----------------------------------------------------------
    @property
    def is_connected(self) -> bool:
        with self._lock:
            return self._connected

    @property
    def is_running(self) -> bool:
        return self._thread is not None and self._thread.is_alive()

    def _emit_status(self, state: str, message: str = "") -> None:
        if self.on_status:
            try:
                self.on_status(state, message)
            except Exception:
                pass

    def _emit_frame(self, frame: CI200Frame) -> None:
        self.frames_received += 1
        if self.on_frame:
            try:
                self.on_frame(frame)
            except Exception:
                pass

    # ---- 열기 / 닫기 ---------------------------------------------------
    def _open_transport(self):
        if self.transport_factory is not None:
            return self.transport_factory()
        import serial  # pyserial
        return serial.Serial(
            port=self.port,
            baudrate=self.baudrate,
            bytesize=self.bytesize,
            parity=self.parity,
            stopbits=self.stopbits,
            timeout=self.timeout,
        )

    def start(self) -> None:
        if self.is_running:
            return
        self._stop_event.clear()
        self.buffer.clear()
        self._thread = threading.Thread(target=self._run, name="CI200SerialReader", daemon=True)
        self._thread.start()

    def stop(self, timeout: float = 2.0) -> None:
        self._stop_event.set()
        t = self._thread
        if t is not None:
            t.join(timeout=timeout)
        self._thread = None
        self._close_transport()

    def _close_transport(self) -> None:
        with self._lock:
            tr = self._transport
            self._transport = None
            self._connected = False
        if tr is not None:
            try:
                tr.close()
            except Exception:
                pass

    # ---- 메인 루프 -----------------------------------------------------
    def _run(self) -> None:
        while not self._stop_event.is_set():
            self._emit_status("connecting", f"{self.port} 연결 중...")
            try:
                transport = self._open_transport()
            except Exception as exc:
                self._emit_status("error", f"{self.port} 열기 실패: {exc}")
                if not self.auto_reconnect:
                    self._emit_status("disconnected", "연결 종료")
                    return
                self.reconnects += 1
                self._emit_status("reconnecting", f"{self.reconnect_delay:.0f}초 후 재연결...")
                self._stop_event.wait(self.reconnect_delay)
                continue

            with self._lock:
                self._transport = transport
                self._connected = True
            self.buffer.clear()
            self._emit_status("connected", f"{self.port} 연결됨 ({self.baudrate}bps)")

            try:
                while not self._stop_event.is_set():
                    try:
                        waiting = getattr(transport, "in_waiting", 0) or 0
                        chunk = transport.read(max(1, min(self.read_size, waiting or 1)))
                    except Exception as exc:
                        self._emit_status("error", f"읽기 오류: {exc}")
                        break
                    if not chunk:
                        continue
                    for raw in self.buffer.feed(chunk):
                        parsed = try_parse_frame(raw)
                        if parsed is not None:
                            self._emit_frame(parsed)
            finally:
                self._close_transport()

            if self._stop_event.is_set():
                break
            if not self.auto_reconnect:
                self._emit_status("disconnected", "연결 종료")
                return
            self.reconnects += 1
            self._emit_status("reconnecting", f"{self.reconnect_delay:.0f}초 후 재연결...")
            self._stop_event.wait(self.reconnect_delay)

        self._emit_status("disconnected", "연결 종료")


# --------------------------------------------------------------------------- #
# 빠른 점검용: 바이트열을 한 번에 프레임 목록으로
# --------------------------------------------------------------------------- #
def parse_stream(data: bytes, strict: bool = False) -> List[CI200Frame]:
    """임의의 바이트 스트림에서 CI-200 프레임을 모두 꺼낸다."""
    buf = FrameBuffer(strict_length=strict)
    return buf.feed_parsed(data)


def describe_frame_bytes(frame: CI200Frame) -> str:
    """디버그용 헥스 덤프."""
    return " ".join(f"{b:02X}" for b in frame.raw)


__all__ = [
    "FRAME_LENGTH", "VALID_STATUS", "VALID_MODES", "VALID_UNITS",
    "DEFAULT_BAUDRATE", "DEFAULT_DEVICE_ID", "DEFAULT_UNIT", "BAUDRATE_TABLE",
    "FrameError", "CI200Frame", "decode_lamp", "build_lamp",
    "encode_ci200_frame", "parse_frame", "try_parse_frame",
    "FrameBuffer", "SerialReader", "list_serial_ports",
    "parse_stream", "describe_frame_bytes",
]
