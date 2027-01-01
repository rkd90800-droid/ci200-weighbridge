# -*- coding: utf-8 -*-
"""엑셀(.xlsx) 내보내기 & 계량표 HTML/PDF/인쇄.

- export_excel(records, path, settings)      : openpyxl 로 서식·열너비·합계행 포함
- build_ticket_html(record, settings, fmt)   : "A4" 양식 / "80mm" 영수증 양식
- build_list_html(records, settings, ...)    : 검색 결과 전체를 A4 가로 표로
- html_to_pdf(html, path, fmt)               : PySide6 QTextDocument -> PDF
- print_html(html, fmt, parent)              : 인쇄 대화상자
- print_preview(html, fmt, parent)           : 미리보기
"""

from __future__ import annotations

import html as _html
import os
from datetime import datetime
from typing import Any, Dict, Iterable, List, Optional

# --------------------------------------------------------------------------- #
# 포맷 도우미
# --------------------------------------------------------------------------- #
def esc(value: Any) -> str:
    return _html.escape("" if value is None else str(value), quote=True)


def format_weight(value: Any, digits: int = 1) -> str:
    """중량 표시: 12450 -> '12,450.0' / None -> '-'."""
    if value is None or value == "":
        return "-"
    try:
        v = float(value)
    except (TypeError, ValueError):
        return str(value)
    if digits <= 0:
        return f"{v:,.0f}"
    return f"{v:,.{digits}f}"


def _settings(settings: Optional[Dict[str, str]]) -> Dict[str, str]:
    defaults = {
        "company_name": "전자저울 전북총판",
        "business_no": "604-09-45608",
        "ceo_name": "강병열",
        "phone": "063-717-5033",
        "address": "전북특별자치도 전주시 덕진구 만성북로 51-25, 스페이스온 지식산업센터 1층 1057호",
        "ticket_note": "계량 후 이상이 있으면 즉시 연락 바랍니다.",
    }
    out = dict(defaults)
    if settings:
        out.update({k: v for k, v in settings.items() if v is not None})
    return out


# --------------------------------------------------------------------------- #
# 엑셀 내보내기
# --------------------------------------------------------------------------- #
EXCEL_HEADERS = [
    "계량번호", "거래처", "차량번호", "품목", "기사명",
    "1차중량", "1차시각", "2차중량", "2차시각",
    "실중량", "단위", "비고",
]
# 1-based 열 번호
COL_NO, COL_CUSTOMER, COL_VEHICLE, COL_ITEM, COL_DRIVER = 1, 2, 3, 4, 5
COL_W1, COL_T1, COL_W2, COL_T2 = 6, 7, 8, 9
COL_NET, COL_UNIT, COL_NOTE = 10, 11, 12
EXCEL_COL_WIDTHS = [18, 18, 13, 16, 10, 12, 19, 12, 19, 12, 7, 24]


def export_excel(
    records: Iterable[Dict[str, Any]],
    path: str,
    settings: Optional[Dict[str, str]] = None,
    *,
    title: Optional[str] = None,
) -> str:
    """계량 기록 목록을 서식 있는 .xlsx 로 저장한다.

    - 1행: 회사명 + 문서 제목 (병합)
    - 2행: 조회 기간 / 건수 / 출력 시각
    - 4행: 머리글 (굵게, 배경색, 테두리, 고정)
    - 5행~: 데이터
    - 마지막 행: 합계 (실중량 합계)
    """
    from openpyxl import Workbook
    from openpyxl.styles import Alignment, Border, Font, PatternFill, Side
    from openpyxl.utils import get_column_letter

    records = list(records)
    st = _settings(settings)
    company = st.get("company_name", "")
    doc_title = title or "차량 계량 대장"

    wb = Workbook()
    ws = wb.active
    ws.title = "계량대장"

    thin = Side(style="thin", color="999999")
    border = Border(left=thin, right=thin, top=thin, bottom=thin)
    center = Alignment(horizontal="center", vertical="center")
    left = Alignment(horizontal="left", vertical="center")
    right = Alignment(horizontal="right", vertical="center")

    ncols = len(EXCEL_HEADERS)

    # --- 1행: 제목 ---------------------------------------------------------
    ws.merge_cells(start_row=1, start_column=1, end_row=1, end_column=ncols)
    c = ws.cell(row=1, column=1, value=f"{company}  {doc_title}")
    c.font = Font(size=16, bold=True)
    c.alignment = center
    ws.row_dimensions[1].height = 28

    # --- 2행: 부제 (기간/건수/출력일) ----------------------------------------
    dates = sorted(
        (r.get("second_time") or r.get("first_time") or "")[:10]
        for r in records if (r.get("second_time") or r.get("first_time"))
    )
    period = f"{dates[0]} ~ {dates[-1]}" if dates else "-"
    ws.merge_cells(start_row=2, start_column=1, end_row=2, end_column=ncols)
    c = ws.cell(
        row=2, column=1,
        value=f"조회기간: {period}    건수: {len(records)}건    출력: {datetime.now():%Y-%m-%d %H:%M}",
    )
    c.font = Font(size=10, color="555555")
    c.alignment = center

    # --- 4행: 머리글 -------------------------------------------------------
    header_row = 4
    header_fill = PatternFill("solid", fgColor="1F3864")
    header_font = Font(bold=True, color="FFFFFF", size=10)
    for i, h in enumerate(EXCEL_HEADERS, start=1):
        cell = ws.cell(row=header_row, column=i, value=h)
        cell.font = header_font
        cell.fill = header_fill
        cell.alignment = center
        cell.border = border
    ws.row_dimensions[header_row].height = 22

    # --- 데이터 ------------------------------------------------------------
    row_idx = header_row + 1
    total_net = 0.0
    for r in records:
        status = r.get("status", "")
        values = [
            r.get("weigh_no", ""),
            r.get("customer", ""),
            r.get("vehicle_no", ""),
            r.get("item", ""),
            r.get("driver", ""),
            r.get("first_weight"),
            r.get("first_time", ""),
            r.get("second_weight"),
            r.get("second_time", ""),
            r.get("net_weight"),
            r.get("unit", ""),
            r.get("note", ""),
        ]
        for i, v in enumerate(values, start=1):
            cell = ws.cell(row=row_idx, column=i, value=v)
            cell.border = border
            cell.font = Font(size=10)
            if i in (COL_NO, COL_VEHICLE, COL_T1, COL_T2, COL_UNIT):
                cell.alignment = center
            elif i in (COL_W1, COL_W2, COL_NET):
                cell.alignment = right
                cell.number_format = "#,##0.0##"
            else:
                cell.alignment = left
        if status == "WAITING":
            # 미출차 건은 회색 표시
            for i in range(1, ncols + 1):
                ws.cell(row=row_idx, column=i).fill = PatternFill("solid", fgColor="FFF2CC")
        ws.row_dimensions[row_idx].height = 19
        if r.get("net_weight") is not None:
            total_net += float(r["net_weight"])
        row_idx += 1

    if not records:
        ws.cell(row=row_idx, column=1, value="검색 결과가 없습니다.")
        ws.merge_cells(start_row=row_idx, start_column=1, end_row=row_idx, end_column=ncols)
        ws.cell(row=row_idx, column=1).alignment = center
        row_idx += 1

    # --- 합계 행 -----------------------------------------------------------
    total_row = row_idx
    ws.merge_cells(start_row=total_row, start_column=1, end_row=total_row, end_column=COL_DRIVER)
    c = ws.cell(row=total_row, column=1, value=f"합계 ({len(records)}건)")
    c.font = Font(bold=True, size=11)
    c.alignment = center
    for i in range(1, ncols + 1):
        cell = ws.cell(row=total_row, column=i)
        cell.border = border
        cell.fill = PatternFill("solid", fgColor="D9E1F2")
    cnet = ws.cell(row=total_row, column=COL_NET, value=round(total_net, 3))
    cnet.number_format = "#,##0.0##"
    cnet.font = Font(bold=True)
    cnet.alignment = right
    ws.row_dimensions[total_row].height = 22

    # --- 열 너비 / 틀고정 / 인쇄설정 ----------------------------------------
    for i, w in enumerate(EXCEL_COL_WIDTHS, start=1):
        ws.column_dimensions[get_column_letter(i)].width = w
    ws.freeze_panes = ws.cell(row=header_row + 1, column=1)
    ws.auto_filter.ref = f"A{header_row}:{get_column_letter(ncols)}{max(header_row, total_row - 1)}"
    ws.print_title_rows = f"{header_row}:{header_row}"
    ws.page_setup.orientation = "landscape"
    ws.page_setup.fitToWidth = 1
    ws.sheet_properties.pageSetUpPr.fitToPage = True

    parent = os.path.dirname(os.path.abspath(path))
    if parent and not os.path.isdir(parent):
        os.makedirs(parent, exist_ok=True)
    wb.save(path)
    return path


def default_excel_filename(date_from: Optional[str] = None, date_to: Optional[str] = None) -> str:
    today = datetime.now().strftime("%Y%m%d")
    a = (date_from or today).replace("-", "")
    b = (date_to or today).replace("-", "")
    if a == b:
        return f"계량대장_{a}.xlsx"
    return f"계량대장_{a}-{b}.xlsx"


# --------------------------------------------------------------------------- #
# 계량표 HTML (A4 / 80mm)
# --------------------------------------------------------------------------- #
_TICKET_CSS_A4 = """
@page { size: A4 portrait; margin: 14mm; }
* { box-sizing: border-box; }
body { font-family: 'Malgun Gothic', '맑은 고딕', 'Noto Sans KR', sans-serif;
       color: #111; margin: 0; }
.sheet { width: 182mm; margin: 0 auto; padding: 2mm 0; }
.head { display: flex; justify-content: space-between; align-items: flex-end;
        border-bottom: 3px solid #1f3864; padding-bottom: 4mm; margin-bottom: 5mm; }
.head .company { font-size: 15pt; font-weight: 700; color: #1f3864; }
.head .company small { display: block; font-size: 8.5pt; font-weight: 400; color: #555; margin-top: 1mm; }
.head .title { font-size: 26pt; font-weight: 800; letter-spacing: 8px; color: #111; }
.meta { width: 100%; border-collapse: collapse; margin-bottom: 5mm; }
.meta td { border: 1px solid #888; padding: 2.6mm 3mm; font-size: 10.5pt; }
.meta td.k { background: #eef2f8; font-weight: 700; width: 22mm; text-align: center; white-space: nowrap; }
.wt { width: 100%; border-collapse: collapse; margin-bottom: 5mm; }
.wt th { background: #1f3864; color: #fff; font-size: 10.5pt; padding: 2.8mm; border: 1px solid #1f3864; }
.wt td { border: 1px solid #888; padding: 3.2mm; font-size: 12pt; text-align: center; }
.wt td.num { text-align: right; font-weight: 700; font-variant-numeric: tabular-nums; }
.wt td.t { font-size: 10.5pt; }
.sum { width: 100%; border-collapse: collapse; margin-bottom: 5mm; }
.sum td { border: 1px solid #888; padding: 2.6mm 3mm; font-size: 11pt; }
.sum td.k { background: #eef2f8; font-weight: 700; text-align: center; width: 24mm; }
.sum td.net { font-size: 20pt; font-weight: 800; text-align: right; font-variant-numeric: tabular-nums; }
.note { border: 1px dashed #999; min-height: 18mm; padding: 3mm; font-size: 10.5pt; margin-bottom: 5mm; }
.note b { display: block; margin-bottom: 1.5mm; color: #1f3864; }
.foot { border-top: 1px solid #bbb; padding-top: 3mm; font-size: 8.5pt; color: #555; line-height: 1.55; }
.sign { margin-top: 7mm; text-align: right; font-size: 10.5pt; }
.sign span { display: inline-block; border-bottom: 1px solid #333; padding: 0 8mm 1mm; margin-left: 2mm; }
"""

_TICKET_CSS_80 = """
@page { size: 80mm auto; margin: 3mm; }
* { box-sizing: border-box; }
body { font-family: 'Malgun Gothic', '맑은 고딕', 'Noto Sans KR', sans-serif;
       width: 74mm; margin: 0; color: #000; font-size: 9.5pt; line-height: 1.45; }
.c { text-align: center; }
.company { font-size: 13pt; font-weight: 800; margin: 0 0 1mm; }
.title { font-size: 11pt; font-weight: 700; letter-spacing: 3px; margin-bottom: 2mm; }
hr { border: none; border-top: 1px dashed #000; margin: 2mm 0; }
table { width: 100%; border-collapse: collapse; }
td { padding: 0.5mm 0; vertical-align: top; font-size: 9.5pt; }
td.k { width: 20mm; color: #333; white-space: nowrap; }
td.v { text-align: right; font-weight: 600; word-break: break-all; }
td.vl { text-align: left; font-weight: 600; word-break: break-all; }
.big { font-size: 15pt; font-weight: 800; text-align: right; }
.note { font-size: 8.5pt; margin-top: 1.5mm; word-break: break-all; }
.foot { font-size: 8pt; color: #222; text-align: center; margin-top: 1.5mm; line-height: 1.4; }
"""


def _lamp_text(r: Dict[str, Any]) -> str:
    if r.get("single_shot"):
        return "1회 단발 계량"
    return "완료" if r.get("status") == "DONE" else "미출차(1차 계량)"


def build_ticket_html(
    record: Dict[str, Any],
    settings: Optional[Dict[str, str]] = None,
    fmt: str = "A4",
    *,
    printed_at: Optional[datetime] = None,
) -> str:
    """계량표 1장의 HTML 을 만든다. fmt='A4' 또는 '80mm'.

    인쇄/PDF 는 Qt 의 QTextDocument 가 그대로 그리므로, Qt 가 지원하는
    HTML 부분집합(표 + bgcolor + 인라인 스타일) 위주로 짠다.
    (브라우저에서 열어도 같은 내용이 보이도록 @page 만 <style> 에 둔다.)
    """
    st = _settings(settings)
    fmt = (fmt or "A4").lower()
    r = record or {}
    unit = esc(r.get("unit") or "kg")
    printed_at = printed_at or datetime.now()

    w1 = format_weight(r.get("first_weight"))
    if r.get("single_shot"):
        w2 = "-"
    else:
        w2 = format_weight(r.get("second_weight")) if r.get("second_weight") is not None else "-"
    net = format_weight(r.get("net_weight")) if r.get("net_weight") is not None else "-"
    loss_pct = float(r.get("loss_pct") or 0)
    loss_w = float(r.get("loss_weight") or 0)
    loss_show = loss_pct > 0 or loss_w > 0
    loss_txt = f"{loss_pct:g}% ({format_weight(loss_w)} {unit})"
    t1 = esc(r.get("first_time") or "-")
    t2 = esc(r.get("second_time") or "-")
    note = esc(r.get("note") or "")
    status_text = _lamp_text(r)
    company = esc(st.get("company_name", ""))
    biz = esc(st.get("business_no", ""))
    phone = esc(st.get("phone", ""))
    addr = esc(st.get("address", ""))
    ceo = esc(st.get("ceo_name", ""))
    ticket_note = esc(st.get("ticket_note", ""))
    weigh_no = esc(r.get("weigh_no") or "-")
    vehicle = esc(r.get("vehicle_no") or "-")
    customer = esc(r.get("customer") or "-")
    item = esc(r.get("item") or "-")
    driver = esc(r.get("driver") or "-")

    if fmt in ("80", "80mm", "receipt", "영수증"):
        return f"""<!DOCTYPE html>
<html lang="ko"><head><meta charset="utf-8"><title>계량표 {weigh_no}</title>
<style>
@page {{ size: 80mm auto; margin: 3mm; }}
body {{ font-family: 'Malgun Gothic', '맑은 고딕', 'Noto Sans KR', sans-serif; }}
</style></head>
<body style="font-family:'Malgun Gothic'; color:#000000; font-size:9pt;">
<p align="center" style="margin:0; font-size:14pt; font-weight:800;">{company}</p>
<p align="center" style="margin:1px 0 0 0; font-size:12pt; font-weight:700;">차량 계량표</p>
<p align="center" style="margin:1px 0 0 0; font-size:8.5pt; color:#333333;">{weigh_no} · {status_text}</p>
<hr>
<table width="100%" border="0" cellspacing="0" cellpadding="1">
  <tr><td width="28%" style="color:#333333;">차량번호</td><td><b>{vehicle}</b></td></tr>
  <tr><td style="color:#333333;">거래처</td><td><b>{customer}</b></td></tr>
  <tr><td style="color:#333333;">품목</td><td><b>{item}</b></td></tr>
  <tr><td style="color:#333333;">기사명</td><td><b>{driver}</b></td></tr>
</table>
<hr>
<table width="100%" border="0" cellspacing="0" cellpadding="1">
  <tr>
    <td width="28%" style="color:#333333;">1차 입차</td>
    <td align="right"><b>{w1} {unit}</b><br><span style="font-size:8pt; color:#555555;">{t1}</span></td>
  </tr>
  <tr>
    <td style="color:#333333;">2차 출차</td>
    <td align="right"><b>{w2} {unit}</b><br><span style="font-size:8pt; color:#555555;">{t2}</span></td>
  </tr>
{f'<tr><td style="color:#333333;">감량</td><td align="right"><b>{loss_txt}</b></td></tr>' if loss_show else ''}
</table>
<hr>
<table width="100%" border="0" cellspacing="0" cellpadding="1">
  <tr><td width="28%" style="color:#333333;">실중량</td><td align="right"><span style="font-size:16pt; font-weight:800;">{net} {unit}</span></td></tr>
</table>
<hr>
{f'<p style="margin:2px 0 0 0; font-size:8.5pt; color:#222222;">비고: {note}</p>' if note else ''}
<p style="margin:2px 0 0 0; font-size:8.5pt; color:#222222;">{ticket_note}</p>
<p align="center" style="margin:4px 0 0 0; font-size:7.5pt; color:#222222;">{company} · 대표 {ceo}<br>사업자번호 {biz} · Tel {phone}<br>{addr}<br>출력 {printed_at:%Y-%m-%d %H:%M}</p>
</body></html>"""

    # ---- A4 -------------------------------------------------------------
    return f"""<!DOCTYPE html>
<html lang="ko"><head><meta charset="utf-8"><title>계량표 {weigh_no}</title>
<style>
@page {{ size: A4 portrait; margin: 14mm; }}
body {{ font-family: 'Malgun Gothic', '맑은 고딕', 'Noto Sans KR', sans-serif; }}
</style></head>
<body style="font-family:'Malgun Gothic'; color:#111111; font-size:10.5pt;">

<table width="100%" border="0" cellspacing="0" cellpadding="0">
  <tr>
    <td valign="bottom">
      <span style="font-size:17pt; font-weight:700; color:#1f3864;">{company}</span><br>
      <span style="font-size:8.5pt; color:#555555;">사업자번호 {biz} · 대표 {ceo} · Tel {phone}</span>
    </td>
    <td align="right" valign="bottom">
      <span style="font-size:24pt; font-weight:800; color:#111111;">차량계량표</span>
    </td>
  </tr>
</table>
<hr>

<table width="100%" border="1" cellspacing="0" cellpadding="4">
  <tr>
    <td bgcolor="#eef2f8" width="13%" align="center"><b><span style="font-size:9.5pt;">계량번호</span></b></td>
    <td width="25%"><span style="font-size:9.5pt;">{weigh_no}</span></td>
    <td bgcolor="#eef2f8" width="12%" align="center"><b><span style="font-size:9.5pt;">계량상태</span></b></td>
    <td width="16%">{status_text}</td>
    <td bgcolor="#eef2f8" width="13%" align="center"><b><span style="font-size:9.5pt;">출력일시</span></b></td>
    <td><span style="font-size:9.5pt;">{printed_at:%Y-%m-%d %H:%M}</span></td>
  </tr>
  <tr>
    <td bgcolor="#eef2f8" align="center"><b><span style="font-size:9.5pt;">차량번호</span></b></td>
    <td><b>{vehicle}</b></td>
    <td bgcolor="#eef2f8" align="center"><b><span style="font-size:9.5pt;">기사명</span></b></td>
    <td>{driver}</td>
    <td bgcolor="#eef2f8" align="center"><b><span style="font-size:9.5pt;">거래처</span></b></td>
    <td>{customer}</td>
  </tr>
  <tr>
    <td bgcolor="#eef2f8" align="center"><b><span style="font-size:9.5pt;">품&nbsp;&nbsp;&nbsp;목</span></b></td>
    <td colspan="5">{item}</td>
  </tr>
</table>

<br>

<table width="100%" border="1" cellspacing="0" cellpadding="8">
  <tr bgcolor="#1f3864">
    <th width="18%" bgcolor="#1f3864"><span style="color:#ffffff;">구분</span></th>
    <th width="32%" bgcolor="#1f3864"><span style="color:#ffffff;">계량시각</span></th>
    <th width="30%" bgcolor="#1f3864"><span style="color:#ffffff;">중량 ({unit})</span></th>
    <th width="20%" bgcolor="#1f3864"><span style="color:#ffffff;">비고</span></th>
  </tr>
  <tr>
    <td align="center"><b>1차 (입차)</b></td>
    <td align="center">{t1}</td>
    <td align="right"><span style="font-size:13pt; font-weight:700;">{w1}</span></td>
    <td></td>
  </tr>
  <tr>
    <td align="center"><b>2차 (출차)</b></td>
    <td align="center">{t2}</td>
    <td align="right"><span style="font-size:13pt; font-weight:700;">{w2}</span></td>
    <td></td>
  </tr>
{f'  <tr><td align="center"><b>감량</b></td><td align="center">{loss_pct:g}%</td><td align="right"><span style="font-size:13pt; font-weight:700;">{format_weight(loss_w)}</span></td><td></td></tr>' if loss_show else ''}
</table>

<br>

<table width="100%" border="1" cellspacing="0" cellpadding="10">
  <tr>
    <td bgcolor="#eef2f8" width="14%" align="center"><b>실&nbsp;중&nbsp;량</b></td>
    <td align="right" width="86%"><span style="font-size:22pt; font-weight:800;">{net} {unit}</span></td>
  </tr>
</table>

<br>

<table width="100%" border="1" cellspacing="0" cellpadding="6">
  <tr>
    <td bgcolor="#eef2f8" width="12%" align="center"><b>비&nbsp;&nbsp;&nbsp;고</b></td>
    <td>{note if note else "&nbsp;"}</td>
  </tr>
</table>

<br>
<p style="font-size:8.5pt; color:#555555; line-height:150%;">
{company} · 사업자등록번호 {biz} · 대표 {ceo} · 전화 {phone}<br>
{addr}<br>
{ticket_note}
</p>
<p align="right" style="font-size:10pt; color:#111111;">
차량 운전자 확인 (서명) ____________ &nbsp;&nbsp;&nbsp; 계량 담당자 (서명) ____________
</p>
</body></html>"""


def build_list_html(
    records: Iterable[Dict[str, Any]],
    settings: Optional[Dict[str, str]] = None,
    *,
    date_from: Optional[str] = None,
    date_to: Optional[str] = None,
    printed_at: Optional[datetime] = None,
) -> str:
    """검색 결과 목록을 A4 가로 표 한 장(또는 여러 장)으로 인쇄하기 위한 HTML."""
    st = _settings(settings)
    records = list(records)
    printed_at = printed_at or datetime.now()
    rows_html: List[str] = []
    total_net = 0.0
    for r in records:
        if r.get("net_weight") is not None:
            total_net += float(r["net_weight"])
        if r.get("single_shot"):
            w2_cell = "1회"
        else:
            w2_cell = format_weight(r.get("second_weight"))
        rows_html.append(
            "<tr>"
            f"<td>{esc(r.get('weigh_no',''))}</td>"
            f"<td>{esc(r.get('customer',''))}</td>"
            f"<td>{esc(r.get('vehicle_no',''))}</td>"
            f"<td>{esc(r.get('item',''))}</td>"
            f"<td>{esc(r.get('first_time',''))}</td>"
            f"<td class='n'>{format_weight(r.get('first_weight'))}</td>"
            f"<td>{esc(r.get('second_time',''))}</td>"
            f"<td class='n'>{w2_cell}</td>"
            f"<td class='n'><b>{format_weight(r.get('net_weight'))}</b></td>"
            f"<td>{esc(r.get('note',''))}</td>"
            "</tr>"
        )
    period = f"{date_from or '-'} ~ {date_to or '-'}"
    css = """
    @page { size: A4 landscape; margin: 10mm; }
    body { font-family: 'Malgun Gothic','맑은 고딕',sans-serif; color:#111; margin:0; font-size:9pt; }
    h1 { font-size:16pt; margin:0 0 1mm; color:#1f3864; }
    .sub { color:#555; font-size:9pt; margin-bottom:3mm; }
    table { width:100%; border-collapse:collapse; }
    th { background:#1f3864; color:#fff; padding:2mm 1.5mm; border:1px solid #1f3864; font-size:8.5pt; }
    td { border:1px solid #999; padding:1.7mm 1.5mm; font-size:8.5pt; }
    td.n { text-align:right; font-variant-numeric: tabular-nums; white-space:nowrap; }
    tr.total td { background:#d9e1f2; font-weight:800; font-size:10pt; }
    """
    total_row = (
        f"<tr class='total'><td colspan='7'>합계 ({len(records)}건)</td>"
        f"<td></td><td class='n'>{format_weight(round(total_net, 3))}</td><td></td></tr>"
    )
    return f"""<!DOCTYPE html>
<html lang="ko"><head><meta charset="utf-8"><title>차량 계량 대장</title>
<style>{css}</style></head><body>
<h1>{esc(st.get('company_name',''))} 차량 계량 대장</h1>
<div class="sub">조회기간 {esc(period)} · {len(records)}건 · 출력 {printed_at:%Y-%m-%d %H:%M}</div>
<table>
<thead><tr>
<th>계량번호</th><th>거래처</th><th>차량번호</th><th>품목</th><th>1차시각</th><th>1차중량</th>
<th>2차시각</th><th>2차중량</th><th>실중량</th><th>비고</th>
</tr></thead>
<tbody>{''.join(rows_html)}{total_row}</tbody>
</table>
<div class="sub" style="margin-top:3mm;">{esc(st.get('company_name',''))} · 사업자번호 {esc(st.get('business_no',''))} · {esc(st.get('phone',''))} · {esc(st.get('address',''))}</div>
</body></html>"""


# --------------------------------------------------------------------------- #
# Qt 인쇄 / PDF (PySide6 가 있을 때만 동적 import)
# --------------------------------------------------------------------------- #
def _is_80mm(fmt: str) -> bool:
    return (fmt or "").lower() in ("80", "80mm", "receipt", "영수증")


def _is_landscape(fmt: str) -> bool:
    return (fmt or "").upper() in ("A4L", "A4-L", "LANDSCAPE", "A4 가로")


def _apply_page_format(printer, fmt: str) -> None:
    """QPrinter 페이지 크기·방향을 양식에 맞춘다."""
    from PySide6.QtCore import QMarginsF, QSizeF
    from PySide6.QtGui import QPageLayout, QPageSize

    fmt = (fmt or "A4").lower()
    if _is_80mm(fmt):
        # 80mm 롤지: 폭 80mm, 길이는 내용에 맞춘다 (html_to_pdf 참고)
        size = QPageSize(QSizeF(80, 297), QPageSize.Millimeter)
        printer.setPageSize(size)
        printer.setPageOrientation(QPageLayout.Portrait)
        printer.setPageMargins(QMarginsF(2, 2, 2, 2), QPageLayout.Millimeter)
    elif _is_landscape(fmt):
        printer.setPageSize(QPageSize(QPageSize.A4))
        printer.setPageOrientation(QPageLayout.Landscape)
        printer.setPageMargins(QMarginsF(10, 10, 10, 10), QPageLayout.Millimeter)
    else:
        printer.setPageSize(QPageSize(QPageSize.A4))
        printer.setPageOrientation(QPageLayout.Portrait)
        printer.setPageMargins(QMarginsF(10, 10, 10, 10), QPageLayout.Millimeter)


def _make_document(html: str):
    from PySide6.QtGui import QTextDocument
    doc = QTextDocument()
    doc.setHtml(html)
    return doc


def html_to_pdf(html: str, path: str, fmt: str = "A4") -> str:
    """HTML 을 PDF 파일로 저장한다 (미리보기/보관용). PySide6 필요.

    fmt: "A4"(세로) / "80mm"(영수증 롤지, 내용 높이에 맞춘 길이) / "A4L"(가로 목록)
    """
    from PySide6.QtCore import QMarginsF, QSizeF
    from PySide6.QtGui import QPageLayout, QPageSize
    from PySide6.QtPrintSupport import QPrinter

    printer = QPrinter(QPrinter.HighResolution)
    printer.setOutputFormat(QPrinter.PdfFormat)
    printer.setOutputFileName(path)
    doc = _make_document(html)

    if _is_80mm(fmt):
        # QTextDocument 의 논리 단위는 인쇄 시 pt 처럼 동작한다 (A4 로 확인).
        # 그래서 80mm - 좌우여백 4mm = 76mm = 215.4pt 폭으로 조판하고
        # 내용 높이만큼 롤지 길이를 잡는다.
        width_pt = (80.0 - 4.0) / 25.4 * 72.0
        doc.setTextWidth(width_pt)
        h_pt = max(60.0, doc.size().height() + 4.0)
        doc.setPageSize(QSizeF(width_pt, h_pt))
        height_mm = h_pt / 72.0 * 25.4 + 5.0
        printer.setPageSize(QPageSize(QSizeF(80.0, height_mm), QPageSize.Millimeter))
        printer.setPageOrientation(QPageLayout.Portrait)
        printer.setPageMargins(QMarginsF(2, 2, 2, 2), QPageLayout.Millimeter)
    elif _is_landscape(fmt):
        printer.setPageSize(QPageSize(QPageSize.A4))
        printer.setPageOrientation(QPageLayout.Landscape)
        printer.setPageMargins(QMarginsF(8, 8, 8, 8), QPageLayout.Millimeter)
        rect = printer.pageRect(QPrinter.Unit.Point)
        doc.setTextWidth(rect.width())
        doc.setPageSize(QSizeF(rect.width(), rect.height()))
    else:
        printer.setPageSize(QPageSize(QPageSize.A4))
        printer.setPageOrientation(QPageLayout.Portrait)
        printer.setPageMargins(QMarginsF(10, 10, 10, 10), QPageLayout.Millimeter)
        rect = printer.pageRect(QPrinter.Unit.Point)
        doc.setTextWidth(rect.width())
        doc.setPageSize(QSizeF(rect.width(), rect.height()))
    doc.print_(printer)
    return path


def print_html(html: str, fmt: str = "A4", parent=None) -> bool:
    """인쇄 대화상자를 띄워 인쇄한다. 실제로 인쇄를 눌렀으면 True."""
    from PySide6.QtPrintSupport import QPrintDialog, QPrinter

    printer = QPrinter(QPrinter.HighResolution)
    printer.setDocName("계량표")
    _apply_page_format(printer, fmt)
    dialog = QPrintDialog(printer, parent)
    dialog.setWindowTitle("계량표 인쇄")
    if dialog.exec() != QPrintDialog.Accepted:
        return False
    doc = _make_document(html)
    doc.print_(printer)
    return True


def print_preview(html: str, fmt: str = "A4", parent=None) -> None:
    """인쇄 미리보기 창."""
    from PySide6.QtPrintSupport import QPrintPreviewDialog, QPrinter

    printer = QPrinter(QPrinter.HighResolution)
    printer.setDocName("계량표")
    _apply_page_format(printer, fmt)
    dialog = QPrintPreviewDialog(printer, parent)
    dialog.setWindowTitle("계량표 미리보기")

    def _render(pr):
        doc = _make_document(html)
        doc.print_(pr)

    dialog.paintRequested.connect(_render)
    dialog.exec()


__all__ = [
    "export_excel", "default_excel_filename", "build_ticket_html",
    "build_list_html", "html_to_pdf", "print_html", "print_preview",
    "format_weight", "EXCEL_HEADERS",
]
