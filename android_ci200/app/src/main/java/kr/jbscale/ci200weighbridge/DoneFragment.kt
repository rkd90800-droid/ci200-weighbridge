package kr.jbscale.ci200weighbridge

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

class DoneFragment : Fragment() {

    private lateinit var db: WeighbridgeDb
    private lateinit var rvDone: RecyclerView
    private lateinit var tvDoneEmpty: TextView
    private lateinit var tvDoneSummary: TextView
    private lateinit var etSearch: EditText
    private lateinit var btnCsv: MaterialButton
    private val adapter = DoneAdapter()

    private var showPrice = false
    private var currentList: List<Weighing> = emptyList()
    private var weightFormat = WeightFormatConfig()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_done, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        db = (requireActivity() as MainActivity).db
        rvDone = view.findViewById(R.id.rvDone)
        tvDoneEmpty = view.findViewById(R.id.tvDoneEmpty)
        tvDoneSummary = view.findViewById(R.id.tvDoneSummary)
        etSearch = view.findViewById(R.id.etSearch)
        btnCsv = view.findViewById(R.id.btnCsv)

        rvDone.layoutManager = LinearLayoutManager(requireContext())
        rvDone.adapter = adapter
        adapter.onClick = { rec -> showActions(rec) }
        btnCsv.setOnClickListener { shareCsv() }
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                reload()
            }
        })
        reload()
    }

    fun onShown() {
        reload()
    }

    fun reload() {
        if (!isAdded || view == null || !::db.isInitialized) return
        showPrice = db.getBool("show_price", false)
        weightFormat = WeightFormatConfig.from(db.getSettings())
        adapter.showPrice = showPrice
        adapter.weightFormat = weightFormat
        val kw = etSearch.text.toString().trim()
        val list = db.searchDone(kw)
        currentList = list
        adapter.setItems(list)
        tvDoneEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        rvDone.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE

        var totalNet = 0.0
        var totalAmount = 0L
        for (r in list) {
            totalNet += r.netWeight
            totalAmount += r.amount
        }
        var summary = "완료 ${list.size}건 · 총 실중량 ${weightFormat.format(totalNet)} kg"
        if (showPrice) summary += " · 총 금액 ${fmtWon(totalAmount.toDouble())} 원"
        tvDoneSummary.text = summary
    }

    private fun showActions(rec: Weighing) {
        val items = arrayOf("계량증명서 PDF 공유", "계량증명서 인쇄", "2차→1차 복귀", "삭제")
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("${rec.vehicleNo} · ${rec.ticketNo}")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> shareSlip(rec)
                    1 -> printSlip(rec)
                    2 -> confirmReopen(rec)
                    3 -> confirmDelete(rec)
                }
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun shareSlip(rec: Weighing) {
        try {
            val ctx = requireContext()
            val file = SlipPdfGenerator.generate(ctx, rec, db.getSettings(), showPrice)
            SlipPdfGenerator.sharePdf(ctx, file, "계량증명서_${rec.ticketNo}")
        } catch (e: Exception) {
            toast("계량증명서 생성 오류: ${e.message}")
        }
    }

    private fun printSlip(rec: Weighing) {
        try {
            val ctx = requireContext()
            val file = SlipPdfGenerator.generate(ctx, rec, db.getSettings(), showPrice)
            SlipPdfGenerator.printPdf(ctx, file, "계량증명서_${rec.ticketNo}")
        } catch (e: Exception) {
            toast("계량증명서 생성 오류: ${e.message}")
        }
    }

    private fun confirmReopen(rec: Weighing) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("2차→1차 복귀")
            .setMessage("${rec.vehicleNo} (${rec.ticketNo}) 기록을 1차 대기 상태로 되돌릴까요?\n2차 중량·실중량은 삭제됩니다.")
            .setPositiveButton("복귀") { _, _ ->
                db.reopenToWaiting(rec.id)
                (activity as? MainActivity)?.notifyDataChanged()
                reload()
                toast("1차 대기로 되돌렸습니다.")
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun confirmDelete(rec: Weighing) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("계량 기록 삭제")
            .setMessage("${rec.vehicleNo} (${rec.ticketNo}) 기록을 삭제할까요?")
            .setPositiveButton("삭제") { _, _ ->
                db.deleteRecord(rec.id)
                (activity as? MainActivity)?.notifyDataChanged()
                reload()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun shareCsv() {
        if (currentList.isEmpty()) {
            toast("내보낼 완료 기록이 없습니다.")
            return
        }
        try {
            val ctx = requireContext()
            val file = CsvExporter.exportCsv(ctx, currentList, showPrice, weightFormat)
            CsvExporter.shareCsv(ctx, file)
        } catch (e: Exception) {
            toast("CSV 생성 오류: ${e.message}")
        }
    }

    private fun toast(message: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }

    private fun fmtWon(v: Double): String {
        return DecimalFormat("#,##0", DecimalFormatSymbols(Locale.US)).format(v)
    }
}
