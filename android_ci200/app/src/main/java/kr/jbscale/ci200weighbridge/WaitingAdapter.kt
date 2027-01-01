package kr.jbscale.ci200weighbridge

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

class WaitingAdapter : RecyclerView.Adapter<WaitingAdapter.VH>() {

    var onSecond: ((Weighing) -> Unit)? = null
    var onDelete: ((Weighing) -> Unit)? = null
    var onRowClick: ((Weighing) -> Unit)? = null

    private val items = ArrayList<Weighing>()

    fun setItems(list: List<Weighing>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val tvPlate: TextView = view.findViewById(R.id.tvPlate)
        val tvDesc: TextView = view.findViewById(R.id.tvDesc)
        val tvDetail: TextView = view.findViewById(R.id.tvDetail)
        val btnSecond: MaterialButton = view.findViewById(R.id.btnRowSecond)
        val btnDelete: MaterialButton = view.findViewById(R.id.btnRowDelete)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_waiting, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val rec = items[position]
        holder.tvPlate.text = rec.vehicleNo.ifEmpty { "(차량번호 없음)" }
        val parts = ArrayList<String>()
        if (rec.itemName.isNotEmpty()) parts.add(rec.itemName)
        if (rec.customer.isNotEmpty()) parts.add(rec.customer)
        holder.tvDesc.text = if (parts.isEmpty()) "-" else parts.joinToString(" · ")
        val time = rec.firstTime.take(16)
        holder.tvDetail.text = "1차 ${fmtKg(rec.firstWeight)} kg · $time · 승원 ${rec.passengers}"
        holder.btnSecond.setOnClickListener { onSecond?.invoke(rec) }
        holder.btnDelete.setOnClickListener { onDelete?.invoke(rec) }
        holder.itemView.setOnClickListener { onRowClick?.invoke(rec) }
    }

    private fun fmtKg(v: Double): String {
        return DecimalFormat("#,##0.###", DecimalFormatSymbols(Locale.US)).format(v)
    }
}
