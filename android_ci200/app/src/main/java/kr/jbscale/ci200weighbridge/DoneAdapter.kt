package kr.jbscale.ci200weighbridge

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

class DoneAdapter : RecyclerView.Adapter<DoneAdapter.VH>() {

    var onClick: ((Weighing) -> Unit)? = null
    var showPrice: Boolean = false

    private val items = ArrayList<Weighing>()

    fun setItems(list: List<Weighing>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val tvSeq: TextView = view.findViewById(R.id.tvDoneSeq)
        val tvPlate: TextView = view.findViewById(R.id.tvDonePlate)
        val tvBadge: TextView = view.findViewById(R.id.tvDoneBadge)
        val tvRoute: TextView = view.findViewById(R.id.tvDoneRoute)
        val tvNet: TextView = view.findViewById(R.id.tvDoneNet)
        val tvPrice: TextView = view.findViewById(R.id.tvDonePrice)
        val tvInfo: TextView = view.findViewById(R.id.tvDoneInfo)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_done, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val rec = items[position]
        val ctx = holder.itemView.context
        holder.tvSeq.text = "#${rec.seqNo} ${rec.ticketNo}"
        holder.tvPlate.text = rec.vehicleNo.ifEmpty { "(없음)" }

        if (rec.singleShot) {
            holder.tvBadge.text = "1회"
            styleBadge(holder.tvBadge, ctx.getColor(R.color.chip_orange_bg), ctx.getColor(R.color.chip_orange_text))
        } else {
            holder.tvBadge.text = "완료"
            styleBadge(holder.tvBadge, ctx.getColor(R.color.chip_green_bg), ctx.getColor(R.color.chip_green_text))
        }

        if (rec.singleShot) {
            holder.tvRoute.text = "1회 계량  ${fmtKg(rec.firstWeight)} kg"
        } else {
            holder.tvRoute.text = "1차 ${fmtKg(rec.firstWeight)} → 2차 ${fmtKg(rec.secondWeight)} kg"
        }

        var netText = "실중량 ${fmtKg(rec.netWeight)} kg   감량 ${fmtKg(rec.lossKg)} kg"
        if (rec.unstableFlag) netText += "  (불안정)"
        holder.tvNet.text = netText

        if (showPrice) {
            holder.tvPrice.visibility = View.VISIBLE
            holder.tvPrice.text = "단가 ${fmtWon(rec.unitPrice)} 원 · 금액 ${fmtWon(rec.amount.toDouble())} 원"
        } else {
            holder.tvPrice.visibility = View.GONE
        }

        val info = ArrayList<String>()
        if (rec.customer.isNotEmpty()) info.add(rec.customer)
        if (rec.itemName.isNotEmpty()) info.add(rec.itemName)
        if (rec.direction.isNotEmpty()) info.add(rec.direction)
        val time = (if (rec.secondTime.isNotEmpty()) rec.secondTime else rec.firstTime).take(16)
        if (time.isNotEmpty()) info.add(time)
        holder.tvInfo.text = if (info.isEmpty()) "-" else info.joinToString(" · ")

        holder.itemView.setOnClickListener { onClick?.invoke(rec) }
    }

    private fun styleBadge(view: TextView, bgColor: Int, textColor: Int) {
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.RECTANGLE
        bg.cornerRadius = 8f * view.resources.displayMetrics.density
        bg.setColor(bgColor)
        view.background = bg
        view.setTextColor(textColor)
    }

    private fun fmtKg(v: Double): String {
        return DecimalFormat("#,##0.###", DecimalFormatSymbols(Locale.US)).format(v)
    }

    private fun fmtWon(v: Double): String {
        return DecimalFormat("#,##0", DecimalFormatSymbols(Locale.US)).format(v)
    }
}
