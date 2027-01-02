package kr.jbscale.ci200weighbridge

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 계량 완료 내역을 엑셀에서 바로 열리는 UTF-8 BOM CSV 로 내보낸다. */
object CsvExporter {

    fun exportCsv(
        context: Context,
        records: List<Weighing>,
        showPrice: Boolean,
        weightFormat: WeightFormatConfig = WeightFormatConfig()
    ): File {
        val dir = File(context.cacheDir, "exports")
        if (!dir.exists()) dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.KOREA).format(Date())
        val file = File(dir, "계량내역_$stamp.csv")

        val headers = ArrayList<String>()
        headers.add("계량번호")
        headers.add("순번")
        headers.add("계량일자")
        headers.add("1차시각")
        headers.add("2차시각")
        headers.add("차량번호")
        headers.add("소속회사")
        headers.add("품명")
        headers.add("거래처")
        headers.add("운전자")
        headers.add("담당자")
        headers.add("탑승인원")
        headers.add("입/출구분")
        headers.add("1차중량")
        headers.add("2차중량")
        headers.add("감량(kg)")
        headers.add("감량(%)")
        headers.add("실중량(kg)")
        headers.add("단위")
        if (showPrice) {
            headers.add("단가")
            headers.add("금액")
        }
        headers.add("비고")
        headers.add("1회")
        headers.add("상태")
        headers.add("불안정")

        val sb = StringBuilder()
        sb.append(headers.joinToString(",") { csvField(it) }).append("\r\n")

        var totalNet = 0.0
        var totalAmount = 0L
        for (r in records) {
            val row = ArrayList<String>()
            row.add(r.ticketNo)
            row.add(r.seqNo.toString())
            row.add(r.weighDate)
            row.add(r.firstTime)
            row.add(r.secondTime)
            row.add(r.vehicleNo)
            row.add(r.companyAffil)
            row.add(r.itemName)
            row.add(r.customer)
            row.add(r.driver)
            row.add(r.manager)
            row.add(r.passengers.toString())
            row.add(r.direction)
            row.add(weightFormat.formatPlain(r.firstWeight))
            row.add(weightFormat.formatPlain(r.secondWeight))
            row.add(weightFormat.formatPlain(r.lossKg))
            row.add(num(r.lossPct))
            row.add(weightFormat.formatPlain(r.netWeight))
            row.add(r.unit)
            if (showPrice) {
                row.add(num(r.unitPrice))
                row.add(r.amount.toString())
            }
            row.add(r.memo)
            row.add(if (r.singleShot) "1회" else "")
            row.add(if (r.status == WeighbridgeDb.STATUS_DONE) "완료" else "대기")
            row.add(if (r.unstableFlag) "Y" else "")
            sb.append(row.joinToString(",") { csvField(it) }).append("\r\n")
            totalNet += r.netWeight
            totalAmount += r.amount
        }

        // 합계 행
        val total = ArrayList<String>()
        for (i in headers.indices) total.add("")
        if (total.isNotEmpty()) total[0] = "합계"
        if (total.size > 17) total[17] = weightFormat.formatPlain(totalNet)
        if (showPrice && total.size > 20) total[20] = totalAmount.toString()
        sb.append(total.joinToString(",") { csvField(it) }).append("\r\n")

        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        FileOutputStream(file).use { out ->
            out.write(bom)
            out.write(sb.toString().toByteArray(Charsets.UTF_8))
            out.flush()
        }
        return file
    }

    private fun num(value: Double): String {
        val f = DecimalFormat("0.###", DecimalFormatSymbols(Locale.US))
        return f.format(value)
    }

    private fun csvField(value: String): String {
        val needsQuote = value.contains(',') || value.contains('"') || value.contains('\n') || value.contains('\r')
        if (!needsQuote) return value
        return "\"" + value.replace("\"", "\"\"") + "\""
    }

    fun shareCsv(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "계량 내역 CSV 공유")
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    }
}
