package kr.jbscale.ci200weighbridge

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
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
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * A4 가로(842 x 595 pt) 3연식 계량증명서 PDF.
 * [공급자] | [  보관용  ] | [공급받는자] 3장 동일 내용 + 점선 절취선.
 */
object SlipPdfGenerator {
    private const val PAGE_W = 842
    private const val PAGE_H = 595
    private val COPY_LABELS = arrayOf("[공급자]", "[  보관용  ]", "[공급받는자]")

    fun generate(context: Context, record: Weighing, settings: Map<String, String>, showPrice: Boolean): File {
        val doc = PdfDocument()
        val pageInfo = PdfDocument.PageInfo.Builder(PAGE_W, PAGE_H, 1).create()
        val page = doc.startPage(pageInfo)
        val canvas = page.canvas
        canvas.drawColor(Color.WHITE)

        val colW = PAGE_W / 3f
        for (i in 0 until 3) {
            val left = colW * i
            val save = canvas.save()
            canvas.translate(left, 0f)
            canvas.clipRect(0f, 0f, colW, PAGE_H.toFloat())
            drawCopy(canvas, colW, record, settings, showPrice, COPY_LABELS[i])
            canvas.restoreToCount(save)
        }

        // 점선 절취선
        val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        dashPaint.color = Color.rgb(80, 80, 80)
        dashPaint.strokeWidth = 1f
        dashPaint.style = Paint.Style.STROKE
        dashPaint.pathEffect = DashPathEffect(floatArrayOf(5f, 4f), 0f)
        canvas.drawLine(colW, 8f, colW, PAGE_H - 8f, dashPaint)
        canvas.drawLine(colW * 2f, 8f, colW * 2f, PAGE_H - 8f, dashPaint)
        doc.finishPage(page)

        val dir = File(context.cacheDir, "slips")
        if (!dir.exists()) dir.mkdirs()
        val rawName = record.ticketNo.ifEmpty { "slip_${record.id}" }
        val safeNo = rawName.replace(Regex("[^A-Za-z0-9_\\-]"), "_")
        val file = File(dir, "계량증명서_$safeNo.pdf")
        FileOutputStream(file).use { out -> doc.writeTo(out) }
        doc.close()
        return file
    }

    private fun drawCopy(
        canvas: Canvas,
        w: Float,
        r: Weighing,
        st: Map<String, String>,
        showPrice: Boolean,
        copyLabel: String
    ) {
        val pad = 12f
        val innerW = w - pad * 2f

        val boldPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        boldPaint.color = Color.rgb(20, 20, 20)
        boldPaint.typeface = Typeface.DEFAULT_BOLD

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        textPaint.color = Color.rgb(20, 20, 20)
        textPaint.typeface = Typeface.DEFAULT

        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        linePaint.color = Color.rgb(30, 30, 30)
        linePaint.strokeWidth = 1f
        linePaint.style = Paint.Style.STROKE

        var y = 22f
        // 제목
        boldPaint.textSize = 19f
        boldPaint.textAlign = Paint.Align.CENTER
        canvas.drawText("계 량 증 명 서", w / 2f, y + 16f, boldPaint)
        y += 22f
        linePaint.strokeWidth = 2f
        canvas.drawLine(pad, y, w - pad, y, linePaint)
        linePaint.strokeWidth = 1f
        y += 15f

        // 사본 라벨
        boldPaint.textSize = 9.5f
        boldPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(copyLabel, w / 2f, y, boldPaint)
        y += 7f

        // 표 내용
        val unit = r.unit.ifEmpty { "kg" }
        val single = r.singleShot
        val w1 = WeighMath.convertWeight(r.firstWeight, unit, "kg")
        val w2 = WeighMath.convertWeight(r.secondWeight, unit, "kg")
        val net = WeighMath.convertWeight(r.netWeight, unit, "kg")
        val loss = WeighMath.convertWeight(r.lossKg, unit, "kg")
        val gross = if (single) w1 else w2
        val tare = if (single) 0.0 else w1
        val dateSrc = r.secondTime.ifEmpty { r.firstTime.ifEmpty { r.weighDate } }

        val rows = ArrayList<Pair<String, String>>()
        rows.add("일 자" to slipDate(dateSrc))
        rows.add("번 호" to r.ticketNo.ifEmpty { "-" })
        rows.add("차량번호" to r.vehicleNo.ifEmpty { "-" })
        rows.add("거래처" to r.customer.ifEmpty { "-" })
        rows.add("품 명" to r.itemName.ifEmpty { "-" })
        rows.add("총중량" to fmtKg(gross) + " kg")
        rows.add("공차중량" to fmtKg(tare) + " kg")
        rows.add("감율 / 감량" to fmtPct(r.lossPct) + " %   " + fmtKg(loss) + " kg")
        rows.add("실중량" to fmtKg(net) + " kg")
        rows.add("계량책임자" to "(인)")
        if (showPrice) {
            rows.add("단 가" to fmtWon(r.unitPrice) + " 원")
            rows.add("금 액" to fmtWon(r.amount.toDouble()) + " 원")
        }
        rows.add("비 고" to r.memo)

        val labelW = innerW * 0.33f
        val rowH = 26f
        val tableLeft = pad
        val tableTop = y
        val tableRight = pad + innerW
        val tableBottom = tableTop + rowH * rows.size

        canvas.drawRect(tableLeft, tableTop, tableRight, tableBottom, linePaint)
        canvas.drawLine(tableLeft + labelW, tableTop, tableLeft + labelW, tableBottom, linePaint)

        for (i in rows.indices) {
            val rowTop = tableTop + rowH * i
            if (i > 0) canvas.drawLine(tableLeft, rowTop, tableRight, rowTop, linePaint)
            val baseline = rowTop + rowH / 2f + 3.5f
            val label = rows[i].first
            val value = rows[i].second

            boldPaint.textSize = 9f
            boldPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(label, tableLeft + labelW / 2f, baseline, boldPaint)

            val isNet = label == "실중량"
            textPaint.typeface = if (isNet) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            textPaint.textSize = if (isNet) 10.5f else 9.5f
            drawFitted(canvas, value, tableLeft + labelW + 5f, baseline, textPaint, innerW - labelW - 10f, Paint.Align.LEFT)
        }

        // 꼬리말
        var fy = tableBottom + 14f
        textPaint.typeface = Typeface.DEFAULT
        textPaint.textSize = 8f
        textPaint.textAlign = Paint.Align.CENTER
        canvas.drawText("상기와 같이 계량하였음을 증명함.", w / 2f, fy, textPaint)

        fy += 18f
        boldPaint.textSize = 14f
        boldPaint.textAlign = Paint.Align.CENTER
        val company = (st["company_name"] ?: "").ifEmpty { "전자저울 전북총판" }
        drawFitted(canvas, company, w / 2f, fy, boldPaint, innerW, Paint.Align.CENTER)

        fy += 12f
        textPaint.typeface = Typeface.DEFAULT
        textPaint.textSize = 6.5f
        val addr = st["company_addr"] ?: ""
        drawFitted(canvas, addr, w / 2f, fy, textPaint, innerW, Paint.Align.CENTER)

        fy += 10f
        val phone = st["company_phone"] ?: ""
        val fax = (st["company_fax"] ?: "").ifEmpty { "-" }
        drawFitted(canvas, "TEL: $phone   FAX: $fax", w / 2f, fy, textPaint, innerW, Paint.Align.CENTER)
    }

    /** 글자가 maxW 를 넘으면 글자 크기를 줄이고, 그래도 넘치면 말줄임 처리해 그린다. */
    private fun drawFitted(
        canvas: Canvas,
        text: String,
        x: Float,
        baseline: Float,
        paint: Paint,
        maxW: Float,
        align: Paint.Align
    ) {
        if (text.isEmpty()) return
        val originalSize = paint.textSize
        paint.textAlign = align
        var size = originalSize
        while (size > 4f && paint.measureText(text) > maxW) {
            size -= 0.5f
            paint.textSize = size
        }
        var out = text
        if (paint.measureText(out) > maxW) {
            var cut = out.length
            while (cut > 1 && paint.measureText(out.substring(0, cut) + "…") > maxW) cut--
            out = out.substring(0, cut) + "…"
        }
        canvas.drawText(out, x, baseline, paint)
        paint.textSize = originalSize
    }

    private fun slipDate(value: String): String {
        val s = value.take(10)
        return try {
            val dt = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).parse(s) ?: return "-"
            SimpleDateFormat("yyyy 년 MM 월 dd 일", Locale.KOREA).format(dt)
        } catch (e: Exception) {
            "-"
        }
    }

    private fun fmtKg(value: Double): String {
        val f = DecimalFormat("#,##0.###", DecimalFormatSymbols(Locale.US))
        return f.format(value)
    }

    private fun fmtWon(value: Double): String {
        val f = DecimalFormat("#,##0.##", DecimalFormatSymbols(Locale.US))
        return f.format(value)
    }

    private fun fmtPct(value: Double): String {
        val f = DecimalFormat("#,##0.####", DecimalFormatSymbols(Locale.US))
        return f.format(value)
    }

    // ------------------------------------------------------------------
    // 공유 / 인쇄
    // ------------------------------------------------------------------
    fun sharePdf(context: Context, file: File, title: String = "계량증명서") {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, title + " 공유")
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    }

    fun printPdf(context: Context, file: File, jobName: String = "계량증명서") {
        val printManager = context.getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return
        val adapter = object : PrintDocumentAdapter() {
            override fun onLayout(
                oldAttributes: PrintAttributes?,
                newAttributes: PrintAttributes?,
                cancellationSignal: CancellationSignal?,
                callback: LayoutResultCallback?,
                extras: Bundle?
            ) {
                if (cancellationSignal != null && cancellationSignal.isCanceled) {
                    callback?.onLayoutCancelled()
                    return
                }
                val info = PrintDocumentInfo.Builder(file.name)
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
                try {
                    val fd = destination ?: return
                    FileInputStream(file).use { input ->
                        FileOutputStream(fd.fileDescriptor).use { out ->
                            input.copyTo(out)
                        }
                    }
                    callback?.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                } catch (e: Exception) {
                    callback?.onWriteFailed(e.message)
                }
            }
        }
        val attrs = PrintAttributes.Builder()
            .setMediaSize(PrintAttributes.MediaSize.ISO_A4.asLandscape())
            .build()
        printManager.print(jobName, adapter, attrs)
    }
}
