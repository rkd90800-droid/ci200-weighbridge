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

class VehicleAdapter : RecyclerView.Adapter<VehicleAdapter.VH>() {

    var onEdit: ((Vehicle) -> Unit)? = null
    var onDelete: ((Vehicle) -> Unit)? = null

    private val items = ArrayList<Vehicle>()

    fun setItems(list: List<Vehicle>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val tvPlate: TextView = view.findViewById(R.id.tvVehiclePlate)
        val tvInfo: TextView = view.findViewById(R.id.tvVehicleInfo)
        val btnEdit: MaterialButton = view.findViewById(R.id.btnVehicleEdit)
        val btnDelete: MaterialButton = view.findViewById(R.id.btnVehicleDelete)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_vehicle, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val v = items[position]
        holder.tvPlate.text = v.plate
        val parts = ArrayList<String>()
        if (v.companyAffil.isNotEmpty()) parts.add(v.companyAffil)
        if (v.itemName.isNotEmpty()) parts.add(v.itemName)
        if (v.customer.isNotEmpty()) parts.add(v.customer)
        if (v.driver.isNotEmpty()) parts.add(v.driver)
        if (v.tareWeight > 0.0) parts.add("공차 " + fmtKg(v.tareWeight) + " kg")
        if (v.passengers > 0) parts.add("승원 " + v.passengers)
        holder.tvInfo.text = if (parts.isEmpty()) "-" else parts.joinToString(" · ")
        holder.btnEdit.setOnClickListener { onEdit?.invoke(v) }
        holder.btnDelete.setOnClickListener { onDelete?.invoke(v) }
    }

    private fun fmtKg(value: Double): String {
        return DecimalFormat("#,##0.###", DecimalFormatSymbols(Locale.US)).format(value)
    }
}
