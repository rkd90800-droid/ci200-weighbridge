package kr.jbscale.ci200weighbridge

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 기록 탭 (v3.0.0) — 모니터 탭의 `저장` 으로 남긴 측정 기록(`measurements`) 목록.
 *
 *  - 필터 칩 **`전체`** | **`오늘`** | **`이번 주`** + 검색칸(메모 · 저울 이름 · 중량 값 · 상태 부분 일치)
 *  - 요약 줄 **`총 N건 · 합계 XXX kg`** — 총중량 단위가 모두 같을 때만 `BigDecimal` 로 정확히 더하고,
 *    섞여 있으면 합산하지 않고 `합계 단위 혼합` 이라고 적는다.
 *  - 최신순 카드 목록: 측정 시각 · 메모 배지 · `저울 1` / `저울 2` / **`총중량`** · 상태 · `인쇄` · `공유` · `삭제`
 *      · **`인쇄`** 는 저장된 기록으로 A4 전표 PDF 를 다시 만들어 [TotalTicketPrinter] 인쇄 창을 연다.
 *      · **`공유`** 는 Android 공유 시트(KakaoTalk · SMS · Mail)로 글을 보낸다.
 *  - 위쪽 **`CSV 내보내기`**: 지금 걸러진 목록을 UTF-8 BOM CSV 로 만들어 공유 시트로 넘긴다(저장소 권한 불필요).
 *  - **`전체 삭제`**: 확인 대화상자 뒤 저장된 기록을 모두 지운다.
 */
class HistoryFragment : Fragment() {

    private lateinit var db: WeighbridgeDb

    private lateinit var tvSummary: TextView
    private lateinit var btnExportCsv: MaterialButton
    private lateinit var btnDeleteAll: MaterialButton
    private lateinit var tvFilterAll: TextView
    private lateinit var tvFilterToday: TextView
    private lateinit var tvFilterWeek: TextView
    private lateinit var etSearch: EditText
    private lateinit var rvHistory: RecyclerView
    private lateinit var tvEmpty: TextView

    private val adapter = HistoryAdapter()
    private var range: HistoryRange = HistoryRange.ALL
    private var allRecords: List<MeasurementRecord> = emptyList()
    private var shownRecords: List<MeasurementRecord> = emptyList()

    private val timeFormat = SimpleDateFormat(MeasurementRecords.DATE_TIME_PATTERN, Locale.KOREA)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_history, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val act = requireActivity() as MainActivity
        db = act.db

        tvSummary = view.findViewById(R.id.tvHistorySummary)
        btnExportCsv = view.findViewById(R.id.btnExportCsv)
        btnDeleteAll = view.findViewById(R.id.btnDeleteAll)
        tvFilterAll = view.findViewById(R.id.tvFilterAll)
        tvFilterToday = view.findViewById(R.id.tvFilterToday)
        tvFilterWeek = view.findViewById(R.id.tvFilterWeek)
        etSearch = view.findViewById(R.id.etHistorySearch)
        rvHistory = view.findViewById(R.id.rvHistory)
        tvEmpty = view.findViewById(R.id.tvHistoryEmpty)

        rvHistory.layoutManager = LinearLayoutManager(requireContext())
        rvHistory.adapter = adapter
        rvHistory.setHasFixedSize(false)

        tvFilterAll.setOnClickListener { selectRange(HistoryRange.ALL) }
        tvFilterToday.setOnClickListener { selectRange(HistoryRange.TODAY) }
        tvFilterWeek.setOnClickListener { selectRange(HistoryRange.WEEK) }
        btnExportCsv.setOnClickListener { exportCsv() }
        btnDeleteAll.setOnClickListener { confirmDeleteAll() }
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                render()
            }
        })

        render()
    }

    fun onShown() {
        if (!isAdded || view == null || !::db.isInitialized) return
        (activity as? MainActivity)?.applyBranding()
        reload()
    }

    /** DB 에서 다시 읽어 목록 · 요약을 그린다. */
    private fun reload() {
        if (!isAdded || !::db.isInitialized) return
        allRecords = db.listMeasurements()
        render()
    }

    private fun selectRange(r: HistoryRange) {
        range = r
        render()
    }

    private fun render() {
        if (!isAdded || !::tvSummary.isInitialized) return
        val now = System.currentTimeMillis()
        val query = etSearch.text?.toString()?.trim().orEmpty()
        shownRecords = MeasurementRecords.filter(allRecords, range, query, now)
        val summary = MeasurementRecords.summarize(shownRecords)
        tvSummary.text = summary.line
        adapter.submit(shownRecords)

        val empty = shownRecords.isEmpty()
        rvHistory.visibility = if (empty) View.GONE else View.VISIBLE
        tvEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        tvEmpty.text = if (allRecords.isEmpty()) {
            "저장된 측정 기록이 없습니다.\n모니터 탭의 저장 버튼으로 지금 중량을 기록하세요."
        } else {
            "조건에 맞는 기록이 없습니다."
        }
        btnExportCsv.isEnabled = !empty
        btnExportCsv.alpha = if (empty) 0.45f else 1f
        btnDeleteAll.isEnabled = allRecords.isNotEmpty()
        btnDeleteAll.alpha = if (allRecords.isEmpty()) 0.45f else 1f
        styleFilters()
    }

    private fun styleFilters() {
        styleFilter(tvFilterAll, range == HistoryRange.ALL)
        styleFilter(tvFilterToday, range == HistoryRange.TODAY)
        styleFilter(tvFilterWeek, range == HistoryRange.WEEK)
    }

    private fun styleFilter(tv: TextView, selected: Boolean) {
        tv.setBackgroundResource(if (selected) R.drawable.bg_filter_on else R.drawable.bg_filter_off)
        tv.setTextColor(
            ContextCompat.getColor(requireContext(), if (selected) R.color.white else R.color.text_secondary)
        )
    }

    // ------------------------------------------------------------------
    // 카드 동작: 인쇄 · 공유 · 삭제
    // ------------------------------------------------------------------

    private fun printRecord(rec: MeasurementRecord) {
        val ctx = context ?: return
        val branding = BrandingSettings.from(db.getSettings())
        val data = MeasurementRecords.toTicketData(rec, branding)
        val opened = TotalTicketPrinter.print(ctx, data)
        if (!opened) toast("인쇄 창을 열 수 없습니다 — 인쇄 서비스를 확인하세요")
    }

    private fun shareRecord(rec: MeasurementRecord) {
        val ctx = context ?: return
        val branding = BrandingSettings.from(db.getSettings())
        val text = MeasurementRecords.shareText(rec, branding)
        if (!FileShareHelper.shareText(ctx, text, "측정 기록 공유")) {
            toast("공유 창을 열 수 없습니다")
        }
    }

    private fun confirmDelete(rec: MeasurementRecord) {
        val ctx = context ?: return
        AlertDialog.Builder(ctx)
            .setTitle("기록 삭제")
            .setMessage("${timeFormat.format(Date(rec.tsMs))} 기록을 삭제할까요? 되돌릴 수 없습니다.")
            .setPositiveButton("삭제") { _, _ ->
                if (db.deleteMeasurement(rec.id)) {
                    toast("기록을 삭제했습니다.")
                    reload()
                } else {
                    toast("기록을 삭제하지 못했습니다.")
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun confirmDeleteAll() {
        val ctx = context ?: return
        val n = allRecords.size
        if (n == 0) {
            toast("삭제할 기록이 없습니다.")
            return
        }
        AlertDialog.Builder(ctx)
            .setTitle("전체 삭제")
            .setMessage("저장된 측정 기록 ${n}건을 모두 삭제할까요? 되돌릴 수 없습니다.")
            .setPositiveButton("전체 삭제") { _, _ ->
                val deleted = db.deleteAllMeasurements()
                toast("측정 기록 ${deleted}건을 모두 삭제했습니다.")
                reload()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    // ------------------------------------------------------------------
    // CSV 내보내기 (UTF-8 BOM · 캐시 FileProvider 공유)
    // ------------------------------------------------------------------

    private fun exportCsv() {
        val ctx = context ?: return
        val records = shownRecords
        if (records.isEmpty()) {
            toast("내보낼 기록이 없습니다.")
            return
        }
        val branding = BrandingSettings.from(db.getSettings())
        val now = System.currentTimeMillis()
        val csv = CsvExportHelper.buildCsv(records, branding, now)
        val name = CsvExportHelper.fileName(now)
        try {
            val file = FileShareHelper.writeText(ctx, name, csv)
            if (!FileShareHelper.share(ctx, file, "text/csv", "측정 기록 CSV 내보내기 (${records.size}건)")) {
                toast("공유 창을 열 수 없습니다")
            }
        } catch (e: Exception) {
            toast("CSV 파일을 만들지 못했습니다")
        }
    }

    private fun toast(message: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------------
    // 목록 어댑터
    // ------------------------------------------------------------------

    private inner class HistoryAdapter : RecyclerView.Adapter<HistoryAdapter.VH>() {

        private var items: List<MeasurementRecord> = emptyList()

        fun submit(list: List<MeasurementRecord>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_measurement, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(items[position])
        }

        inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val tvTime: TextView = itemView.findViewById(R.id.tvItemTime)
            private val tvMemo: TextView = itemView.findViewById(R.id.tvItemMemo)
            private val tvS1Label: TextView = itemView.findViewById(R.id.tvItemS1Label)
            private val tvS1Value: TextView = itemView.findViewById(R.id.tvItemS1Value)
            private val tvS1Status: TextView = itemView.findViewById(R.id.tvItemS1Status)
            private val tvS2Label: TextView = itemView.findViewById(R.id.tvItemS2Label)
            private val tvS2Value: TextView = itemView.findViewById(R.id.tvItemS2Value)
            private val tvS2Status: TextView = itemView.findViewById(R.id.tvItemS2Status)
            private val tvTotalValue: TextView = itemView.findViewById(R.id.tvItemTotalValue)
            private val tvTotalStatus: TextView = itemView.findViewById(R.id.tvItemTotalStatus)
            private val btnPrint: MaterialButton = itemView.findViewById(R.id.btnItemPrint)
            private val btnShare: MaterialButton = itemView.findViewById(R.id.btnItemShare)
            private val btnDelete: MaterialButton = itemView.findViewById(R.id.btnItemDelete)

            fun bind(r: MeasurementRecord) {
                val ctx: Context = itemView.context
                tvTime.text = timeFormat.format(Date(r.tsMs))

                val memo = r.memo.trim()
                if (memo.isNotEmpty()) {
                    tvMemo.text = "메모 · $memo"
                    tvMemo.visibility = View.VISIBLE
                } else {
                    tvMemo.visibility = View.GONE
                }

                bindScale(ctx, tvS1Label, tvS1Value, tvS1Status, r.s1Label, r.s1Value, r.s1Status, "저울 1")
                bindScale(ctx, tvS2Label, tvS2Value, tvS2Status, r.s2Label, r.s2Value, r.s2Status, "저울 2")

                val hasTotal = r.hasTotal
                tvTotalValue.text = if (hasTotal) MeasurementRecords.totalDisplay(r) else "----"
                tvTotalValue.setTextColor(
                    ContextCompat.getColor(ctx, if (hasTotal) R.color.text_primary else R.color.text_muted)
                )
                val totalStatus = r.totalStatus.trim()
                if (totalStatus.isEmpty()) {
                    tvTotalStatus.visibility = View.GONE
                } else {
                    tvTotalStatus.visibility = View.VISIBLE
                    tvTotalStatus.text = totalStatus
                    val pill = totalStatusPill(totalStatus)
                    styleStatusPill(tvTotalStatus, pill.first, pill.second)
                }

                btnPrint.setOnClickListener { printRecord(r) }
                btnShare.setOnClickListener { shareRecord(r) }
                btnDelete.setOnClickListener { confirmDelete(r) }
            }

            private fun bindScale(
                ctx: Context,
                tvLabel: TextView,
                tvValue: TextView,
                tvStatus: TextView,
                label: String,
                value: String,
                status: String,
                fallbackLabel: String
            ) {
                tvLabel.text = label.ifBlank { fallbackLabel }
                val hasValue = value.isNotBlank()
                tvValue.text = if (hasValue) value.trim() else "----"
                tvValue.setTextColor(
                    ContextCompat.getColor(ctx, if (hasValue) R.color.text_primary else R.color.text_muted)
                )
                val st = status.trim()
                if (st.isEmpty()) {
                    tvStatus.visibility = View.GONE
                } else {
                    tvStatus.visibility = View.VISIBLE
                    tvStatus.text = st
                    val pill = scaleStatusPill(st)
                    styleStatusPill(tvStatus, pill.first, pill.second)
                }
            }

            /** 상태 글자를 둥근 pill 배경으로 감싼다(모니터 화면 상태 pill과 같은 색 계열). */
            private fun styleStatusPill(tv: TextView, bgRes: Int, textRes: Int) {
                val density = tv.resources.displayMetrics.density
                if (tv.tag != bgRes) {
                    val bg = GradientDrawable()
                    bg.shape = GradientDrawable.RECTANGLE
                    bg.cornerRadius = 9f * density
                    bg.setColor(ContextCompat.getColor(tv.context, bgRes))
                    tv.background = bg
                    tv.setPadding((7f * density).toInt(), (2f * density).toInt(), (7f * density).toInt(), (2f * density).toInt())
                    tv.tag = bgRes
                }
                tv.setTextColor(ContextCompat.getColor(tv.context, textRes))
            }
        }
    }

    /** 저울 상태 → (배경색, 글자색). */
    private fun scaleStatusPill(status: String): Pair<Int, Int> {
        return when (status.trim()) {
            MeasurementRecords.STATUS_STABLE -> R.color.pill_ok_bg to R.color.pill_ok_text
            MeasurementRecords.STATUS_UNSTABLE -> R.color.pill_warn_bg to R.color.pill_warn_text
            MeasurementRecords.STATUS_OVERLOAD, "오류" -> R.color.pill_err_bg to R.color.pill_err_text
            else -> R.color.pill_off_bg to R.color.pill_off_text
        }
    }

    /** 총중량 상태 문구 → (배경색, 글자색). */
    private fun totalStatusPill(status: String): Pair<Int, Int> {
        val s = status.trim()
        return when {
            s.contains("양쪽 안정") -> R.color.pill_ok_bg to R.color.pill_ok_text
            s.contains("불안정") || s.contains("만)") -> R.color.pill_warn_bg to R.color.pill_warn_text
            s.contains("과부하") || s.contains("오류") || s.contains("불일치") -> R.color.pill_err_bg to R.color.pill_err_text
            else -> R.color.pill_off_bg to R.color.pill_off_text
        }
    }
}
