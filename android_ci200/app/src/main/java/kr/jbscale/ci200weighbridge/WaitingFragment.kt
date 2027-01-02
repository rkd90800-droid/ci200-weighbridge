package kr.jbscale.ci200weighbridge

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class WaitingFragment : Fragment() {

    private lateinit var db: WeighbridgeDb
    private lateinit var rvWaiting: RecyclerView
    private lateinit var tvWaitingCount: TextView
    private lateinit var tvWaitingEmpty: TextView
    private val adapter = WaitingAdapter()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_waiting, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        db = (requireActivity() as MainActivity).db
        rvWaiting = view.findViewById(R.id.rvWaiting)
        tvWaitingCount = view.findViewById(R.id.tvWaitingCount)
        tvWaitingEmpty = view.findViewById(R.id.tvWaitingEmpty)
        rvWaiting.layoutManager = LinearLayoutManager(requireContext())
        rvWaiting.adapter = adapter
        adapter.onSecond = { rec -> openSecond(rec) }
        adapter.onRowClick = { rec -> openSecond(rec) }
        adapter.onDelete = { rec -> confirmDelete(rec) }
        reload()
    }

    fun onShown() {
        reload()
    }

    fun reload() {
        if (!isAdded || view == null || !::db.isInitialized) return
        adapter.weightFormat = WeightFormatConfig.from(db.getSettings())
        val items = db.getWaiting()
        adapter.setItems(items)
        tvWaitingCount.text = "대기 ${items.size}대"
        tvWaitingEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        rvWaiting.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun openSecond(rec: Weighing) {
        val act = activity as? MainActivity ?: return
        act.openSecondWeighing(rec)
        Toast.makeText(requireContext(), "${rec.vehicleNo} — 2차 계량 모드로 불러왔습니다.", Toast.LENGTH_SHORT).show()
    }

    private fun confirmDelete(rec: Weighing) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("1차 대기 기록 삭제")
            .setMessage("${rec.vehicleNo} (${rec.ticketNo}) 1차 대기 기록을 삭제할까요?")
            .setPositiveButton("삭제") { _, _ ->
                db.deleteRecord(rec.id)
                (activity as? MainActivity)?.notifyDataChanged()
                reload()
            }
            .setNegativeButton("취소", null)
            .show()
    }
}
