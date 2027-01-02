package kr.jbscale.ci200weighbridge

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import java.io.FileOutputStream

/**
 * v2.2.0 — `전표 인쇄` 버튼이 여는 1장짜리 A4 중량 측정 전표 PDF.
 *
 * Android 기본 `PdfDocument` + `PrintManager` 만 쓴다 — 외부 라이브러리·런타임 권한이 필요 없다.
 * [PrintManager.print] 가 여는 Android 기본 인쇄 창에서 Wi-Fi 프린터 · 블루투스 인쇄 서비스 ·
 * Mopria/Samsung/HP/Epson 프린터 · **"PDF로 저장"** 을 모두 고를 수 있다.
 *
 * 종이에 그리는 내용은 전부 [TotalTicketData](순수 Kotlin)에서 오고, 여기서는 좌표만 잡는다.
 * A4 세로(72dpi 기준 595 × 842 pt):
 *
 *                      중량 측정 전표
 *                    2027-01-02 15:24:31
 *   ──────────────────────────────────────────
 *   저울 1                            346 kg (안정)
 *   ──────────────────────────────────────────
 *   저울 2                           1.65 kg (안정)
 *   ┌────────────────────────────────────────┐
 *   │ 총중량 (합계)                 347.65 kg │
 *   │                           ✓ 양쪽 안정   │
 *   └────────────────────────────────────────┘
 *                        CI-600 모니터
 */
object TotalTicketPrinter {

    /** A4 세로 (72dpi 기준 point) */
    const val PAGE_WIDTH = 595
    const val PAGE_HEIGHT = 842

    const val JOB_NAME = "CI-600 중량 전표"

    private const val LEFT = 56f
    private const val RIGHT = 539f
    private const val BOX_PAD = 24f

    private val COLOR_INK = Color.rgb(15, 23, 42)
    private val COLOR_SLATE = Color.rgb(51, 65, 85)
    private val COLOR_MUTED = Color.rgb(100, 116, 139)
    private val COLOR_RULE = Color.rgb(226, 232, 240)
    private val COLOR_NAVY = Color.rgb(15, 23, 42)
    private val COLOR_SKY = Color.rgb(56, 189, 248)
    private val COLOR_SKY_TEXT = Color.rgb(147, 197, 253)
    private val COLOR_OK = Color.rgb(134, 239, 172)
    private val COLOR_WARN = Color.rgb(253, 230, 138)
    private val COLOR_ERR = Color.rgb(252, 165, 165)
    private val COLOR_IDLE = Color.rgb(148, 163, 184)
    private val COLOR_WHITE = Color.WHITE

    // 세로 위치 (pt)
    private const val Y_TITLE = 112f
    private const val Y_DATE = 150f
    private const val Y_RULE_HEAD = 184f
    private const val Y_ROW1 = 262f
    private const val Y_ROW_DIVIDER = 322f
    private const val Y_ROW2 = 384f
    private const val BOX_TOP = 446f
    private const val BOX_BOTTOM = 656f
    private const val Y_BOX_LABEL = 500f
    private const val Y_BOX_VALUE = 558f
    private const val Y_BOX_NOTE = 614f
    private const val Y_FOOTER = 772f

    /** 1페이지 PDF 문서를 만든다 (인쇄 창 없이 파일·바이트로도 쓸 수 있게 공개). */
    fun buildDocument(data: TotalTicketData): PdfDocument {
        val doc = PdfDocument()
        val info = PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, 1).create()
        val page = doc.startPage(info)
        try {
            drawTicket(page.canvas, data)
        } finally {
            doc.finishPage(page)
        }
        return doc
    }

    /** 문서에 전표를 그린다. 좌표만 이 함수가 알고, 내용은 [TotalTicketData] 뿐이다. */
    fun drawTicket(canvas: Canvas, data: TotalTicketData) {
        canvas.drawColor(COLOR_WHITE)

        // 제목
        val titlePaint = boldPaint(32f, COLOR_INK, Paint.Align.CENTER)
        canvas.drawText(data.title, PAGE_WIDTH / 2f, baselineFor(Y_TITLE, titlePaint), titlePaint)

        // 측정 시각
        val datePaint = regularPaint(14f, COLOR_MUTED, Paint.Align.CENTER)
        canvas.drawText(data.dateTime, PAGE_WIDTH / 2f, baselineFor(Y_DATE, datePaint), datePaint)

        // 머리 굵은 구분선
        val headRule = fillPaint(COLOR_INK)
        canvas.drawRect(LEFT, Y_RULE_HEAD, RIGHT, Y_RULE_HEAD + 2.5f, headRule)

        // 저울 1 · 저울 2
        drawScaleRow(canvas, data.scale1Label, data.scale1Value, Y_ROW1)
        canvas.drawRect(LEFT, Y_ROW_DIVIDER, RIGHT, Y_ROW_DIVIDER + 1.2f, fillPaint(COLOR_RULE))
        drawScaleRow(canvas, data.scale2Label, data.scale2Value, Y_ROW2)

        // 합계 상자 (딥 네이비 + 스카이 테두리 — 화면의 총중량 카드와 같은 색)
        val box = RectF(LEFT, BOX_TOP, RIGHT, BOX_BOTTOM)
        val boxFill = fillPaint(COLOR_NAVY)
        canvas.drawRoundRect(box, 18f, 18f, boxFill)
        val boxStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f
            color = COLOR_SKY
        }
        canvas.drawRoundRect(box, 18f, 18f, boxStroke)

        val boxLabelPaint = boldPaint(16f, COLOR_SKY_TEXT, Paint.Align.LEFT)
        canvas.drawText(data.totalLabel, LEFT + BOX_PAD, baselineFor(Y_BOX_LABEL, boxLabelPaint), boxLabelPaint)

        val totalColor = if (data.totalAvailable) COLOR_WHITE else COLOR_IDLE
        val totalPaint = boldPaint(46f, totalColor, Paint.Align.RIGHT)
        fitTextSize(totalPaint, data.totalValue, RIGHT - LEFT - BOX_PAD * 2f, 22f)
        canvas.drawText(data.totalValue, RIGHT - BOX_PAD, baselineFor(Y_BOX_VALUE, totalPaint), totalPaint)

        val notePaint = boldPaint(14f, noteColor(data.totalAvailable, data.totalNote), Paint.Align.RIGHT)
        fitTextSize(notePaint, data.totalNote, RIGHT - LEFT - BOX_PAD * 2f, 10f)
        canvas.drawText(data.totalNote, RIGHT - BOX_PAD, baselineFor(Y_BOX_NOTE, notePaint), notePaint)

        // 아래 여백 표시
        val footerPaint = regularPaint(11f, COLOR_MUTED, Paint.Align.CENTER)
        canvas.drawText(data.footer, PAGE_WIDTH / 2f, baselineFor(Y_FOOTER, footerPaint), footerPaint)
    }

    /**
     * Android 기본 인쇄 창을 연다. Wi-Fi/블루투스 프린터와 "PDF로 저장" 모두 이 창에서 고른다.
     * 인쇄 서비스를 쓸 수 없거나 창을 열지 못하면 false.
     */
    fun print(context: Context, data: TotalTicketData, jobName: String = JOB_NAME): Boolean {
        val pm = context.getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return false
        val attrs = PrintAttributes.Builder()
            .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
            .setResolution(PrintAttributes.Resolution("ci600", "ci600", 300, 300))
            .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
            .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
            .build()
        return try {
            pm.print(jobName, TicketPrintAdapter(data), attrs)
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 인쇄 창이 레이아웃·쓰기를 요청할 때마다 [TotalTicketData] 로 1페이지 PDF 를 새로 만들어 스트림에 쓴다.
     * (용지·설정을 바꾸면 onWrite 가 여러 번 불릴 수 있어, 매번 새 문서를 만들어 안전하다)
     */
    private class TicketPrintAdapter(private val data: TotalTicketData) : PrintDocumentAdapter() {

        override fun onLayout(
            oldAttributes: PrintAttributes?,
            newAttributes: PrintAttributes?,
            cancellationSignal: CancellationSignal?,
            callback: LayoutResultCallback?,
            extras: Bundle?
        ) {
            if (cancellationSignal?.isCanceled == true) {
                callback?.onLayoutCancelled()
                return
            }
            val info = PrintDocumentInfo.Builder("CI600_중량전표.pdf")
                .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(1)
                .build()
            callback?.onLayoutFinished(info, true)
        }

        override fun onWrite(
            pages: Array<out PageRange>?,
            destination: ParcelFileDescriptor?,
            cancellationSignal: CancellationSignal?,
            callback: WriteResultCallback?
        ) {
            if (destination == null) {
                callback?.onWriteFailed("인쇄 출력 스트림이 없습니다")
                return
            }
            var doc: PdfDocument? = null
            try {
                doc = buildDocument(data)
                FileOutputStream(destination.fileDescriptor).use { out ->
                    doc.writeTo(out)
                    out.flush()
                }
                callback?.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
            } catch (e: Exception) {
                callback?.onWriteFailed(e.message ?: "전표 PDF를 쓰지 못했습니다")
            } finally {
                try {
                    doc?.close()
                } catch (e: Exception) {
                    // 이미 닫힘
                }
                try {
                    destination.close()
                } catch (e: Exception) {
                    // 이미 닫힘
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 그리기 도우미
    // ------------------------------------------------------------------

    /** 왼쪽: 저울 이름, 오른쪽: `346 kg` 굵게 + `(안정)` 회색. 값이 없으면 `미연결` 처럼 사유만 회색으로. */
    private fun drawScaleRow(canvas: Canvas, label: String, value: String, centerY: Float) {
        val labelPaint = boldPaint(17f, COLOR_SLATE, Paint.Align.LEFT)
        fitTextSize(labelPaint, label, 220f, 12f)
        canvas.drawText(label, LEFT, baselineFor(centerY, labelPaint), labelPaint)

        val split = splitStatus(value)
        val main = split.first
        val status = split.second

        var statusWidth = 0f
        if (status.isNotEmpty()) {
            val statusPaint = regularPaint(15f, COLOR_MUTED, Paint.Align.RIGHT)
            statusWidth = statusPaint.measureText(status)
            canvas.drawText(status, RIGHT, baselineFor(centerY, statusPaint), statusPaint)
        }

        val mainPaint = if (status.isEmpty()) {
            regularPaint(21f, COLOR_MUTED, Paint.Align.RIGHT)
        } else {
            boldPaint(26f, COLOR_INK, Paint.Align.RIGHT)
        }
        val rightEdge = RIGHT - if (status.isNotEmpty()) statusWidth + 5f else 0f
        fitTextSize(mainPaint, main, rightEdge - (LEFT + 130f), 14f)
        canvas.drawText(main, rightEdge, baselineFor(centerY, mainPaint), mainPaint)
    }

    /** `"346 kg (안정)"` → `("346 kg", "(안정)")`. 괄호가 없으면 `("미연결", "")`. */
    private fun splitStatus(value: String): Pair<String, String> {
        if (!value.endsWith(")")) return value to ""
        val idx = value.lastIndexOf(" (")
        if (idx <= 0) return value to ""
        return value.substring(0, idx) to value.substring(idx + 1)
    }

    private fun noteColor(totalAvailable: Boolean, note: String): Int {
        if (!totalAvailable) {
            return when {
                note.contains("양쪽 안정") -> COLOR_OK
                note.contains("불일치") || note.contains("과부하") || note.contains("오류") -> COLOR_ERR
                note.contains("불안정") || note.contains("만)") -> COLOR_WARN
                else -> COLOR_IDLE
            }
        }
        return when {
            note.contains("양쪽 안정") -> COLOR_OK
            note.contains("불안정") || note.contains("만)") -> COLOR_WARN
            else -> COLOR_IDLE
        }
    }

    private fun fillPaint(color: Int): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        this.color = color
    }

    private fun boldPaint(size: Float, color: Int, align: Paint.Align): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        this.color = color
        textAlign = align
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun regularPaint(size: Float, color: Int, align: Paint.Align): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        this.color = color
        textAlign = align
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
    }

    /** 글자 높이 가운데가 [centerY] 에 오도록 baseline y 를 잡는다. */
    private fun baselineFor(centerY: Float, paint: Paint): Float {
        val fm = paint.fontMetrics
        return centerY - (fm.ascent + fm.descent) / 2f
    }

    /** [maxWidth] 를 넘으면 [minSize] 까지 글자 크기를 줄인다 (긴 합계·이름이 칸을 넘지 않게). */
    private fun fitTextSize(paint: Paint, text: String, maxWidth: Float, minSize: Float) {
        var size = paint.textSize
        while (size > minSize && paint.measureText(text) > maxWidth) {
            size -= 1f
            paint.textSize = size
        }
    }
}
