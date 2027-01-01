package kr.jbscale.ci200weighbridge

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

class SettingsFragment : Fragment() {

    private lateinit var db: WeighbridgeDb
    private lateinit var etHost: EditText
    private lateinit var etPort: EditText
    private lateinit var swSim: SwitchCompat
    private lateinit var btnConnect: MaterialButton
    private lateinit var tvConnStatus: TextView
    private lateinit var swUnstable: SwitchCompat
    private lateinit var swPopup: SwitchCompat
    private lateinit var swPrice: SwitchCompat
    private lateinit var swAutoPrint: SwitchCompat
    private lateinit var etCompanyName: EditText
    private lateinit var etCompanyPhone: EditText
    private lateinit var etCompanyFax: EditText
    private lateinit var etCompanyAddr: EditText
    private lateinit var etTicketPrefix: EditText
    private lateinit var btnSaveSettings: MaterialButton
    private lateinit var btnVehicleManage: MaterialButton
    private lateinit var tvVehicleCount: TextView

    private var loading = false

    private val stateListener: (String) -> Unit = { state -> updateConnStatus(state) }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_settings, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val act = requireActivity() as MainActivity
        db = act.db
        bindViews(view)
        loadSettings()
        setupListeners()
        act.addStateListener(stateListener)
        updateConnStatus(act.sourceState)
        refreshVehicleCount()
    }

    override fun onDestroyView() {
        (activity as? MainActivity)?.removeStateListener(stateListener)
        super.onDestroyView()
    }

    fun onShown() {
        if (!isAdded || view == null || !::db.isInitialized) return
        val act = activity as? MainActivity
        updateConnStatus(act?.sourceState ?: "disconnected")
        refreshVehicleCount()
    }

    private fun bindViews(view: View) {
        etHost = view.findViewById(R.id.etHost)
        etPort = view.findViewById(R.id.etPort)
        swSim = view.findViewById(R.id.swSim)
        btnConnect = view.findViewById(R.id.btnConnect)
        tvConnStatus = view.findViewById(R.id.tvConnStatus)
        swUnstable = view.findViewById(R.id.swUnstable)
        swPopup = view.findViewById(R.id.swPopup)
        swPrice = view.findViewById(R.id.swPrice)
        swAutoPrint = view.findViewById(R.id.swAutoPrint)
        etCompanyName = view.findViewById(R.id.etCompanyName)
        etCompanyPhone = view.findViewById(R.id.etCompanyPhone)
        etCompanyFax = view.findViewById(R.id.etCompanyFax)
        etCompanyAddr = view.findViewById(R.id.etCompanyAddr)
        etTicketPrefix = view.findViewById(R.id.etTicketPrefix)
        btnSaveSettings = view.findViewById(R.id.btnSaveSettings)
        btnVehicleManage = view.findViewById(R.id.btnVehicleManage)
        tvVehicleCount = view.findViewById(R.id.tvVehicleCount)
    }

    private fun loadSettings() {
        loading = true
        val s = db.getSettings()
        etHost.setText(s["tcp_host"] ?: "192.168.1.100")
        etPort.setText(s["tcp_port"] ?: "4001")
        swSim.isChecked = (s["sim_mode"] ?: "1") == "1"
        swUnstable.isChecked = (s["allow_unstable"] ?: "1") == "1"
        swPopup.isChecked = (s["vehicle_popup_enabled"] ?: "1") == "1"
        swPrice.isChecked = (s["show_price"] ?: "0") == "1"
        swAutoPrint.isChecked = (s["auto_print"] ?: "1") == "1"
        etCompanyName.setText(s["company_name"] ?: "")
        etCompanyPhone.setText(s["company_phone"] ?: "")
        etCompanyFax.setText(s["company_fax"] ?: "")
        etCompanyAddr.setText(s["company_addr"] ?: "")
        etTicketPrefix.setText(s["ticket_prefix"] ?: "W")
        loading = false
    }

    private fun setupListeners() {
        swSim.setOnCheckedChangeListener { _, isChecked ->
            if (loading) return@setOnCheckedChangeListener
            db.setSetting("sim_mode", if (isChecked) "1" else "0")
            saveHostPort()
            toast(if (isChecked) "시뮬레이터 모드로 전환합니다." else "Wi-Fi 컨버터에 연결합니다.")
            (activity as? MainActivity)?.restartSource()
        }
        swUnstable.setOnCheckedChangeListener { _, isChecked ->
            if (loading) return@setOnCheckedChangeListener
            db.setSetting("allow_unstable", if (isChecked) "1" else "0")
        }
        swPopup.setOnCheckedChangeListener { _, isChecked ->
            if (loading) return@setOnCheckedChangeListener
            db.setSetting("vehicle_popup_enabled", if (isChecked) "1" else "0")
        }
        swPrice.setOnCheckedChangeListener { _, isChecked ->
            if (loading) return@setOnCheckedChangeListener
            db.setSetting("show_price", if (isChecked) "1" else "0")
        }
        swAutoPrint.setOnCheckedChangeListener { _, isChecked ->
            if (loading) return@setOnCheckedChangeListener
            db.setSetting("auto_print", if (isChecked) "1" else "0")
        }
        btnSaveSettings.setOnClickListener { saveAll() }
        btnConnect.setOnClickListener { onConnectClicked() }
        btnVehicleManage.setOnClickListener { showVehicleListDialog() }
    }

    private fun saveHostPort() {
        val host = etHost.text.toString().trim().ifEmpty { "192.168.1.100" }
        val port = (etPort.text.toString().trim().toIntOrNull() ?: 4001).coerceIn(1, 65535)
        db.setSetting("tcp_host", host)
        db.setSetting("tcp_port", port.toString())
    }

    private fun saveAll() {
        val values = LinkedHashMap<String, String>()
        values["tcp_host"] = etHost.text.toString().trim().ifEmpty { "192.168.1.100" }
        values["tcp_port"] = (etPort.text.toString().trim().toIntOrNull() ?: 4001).coerceIn(1, 65535).toString()
        values["sim_mode"] = if (swSim.isChecked) "1" else "0"
        values["allow_unstable"] = if (swUnstable.isChecked) "1" else "0"
        values["vehicle_popup_enabled"] = if (swPopup.isChecked) "1" else "0"
        values["show_price"] = if (swPrice.isChecked) "1" else "0"
        values["auto_print"] = if (swAutoPrint.isChecked) "1" else "0"
        values["company_name"] = etCompanyName.text.toString().trim()
        values["company_phone"] = etCompanyPhone.text.toString().trim()
        values["company_fax"] = etCompanyFax.text.toString().trim()
        values["company_addr"] = etCompanyAddr.text.toString().trim()
        values["ticket_prefix"] = etTicketPrefix.text.toString().trim().ifEmpty { "W" }
        db.setSettings(values)
        toast("설정을 저장했습니다.")
        (activity as? MainActivity)?.restartSource()
    }

    private fun onConnectClicked() {
        val act = activity as? MainActivity ?: return
        val state = act.sourceState
        val running = state == "sim" || state == "connected" || state == "connecting" || state == "reconnecting"
        if (running) {
            act.stopSource()
            toast("연결을 해제했습니다.")
        } else {
            saveHostPort()
            act.restartSource()
            toast(if (swSim.isChecked) "시뮬레이터를 시작합니다." else "Wi-Fi 컨버터에 연결합니다.")
        }
    }

    private fun updateConnStatus(state: String) {
        if (!isAdded || !::tvConnStatus.isInitialized) return
        val text = when (state) {
            "sim" -> "SIM 동작 중 — 시뮬레이터로 시험 중입니다."
            "connected" -> "Wi-Fi 연결됨 — " + etHost.text.toString().trim() + " : " + etPort.text.toString().trim()
            "connecting" -> "연결 중…"
            "reconnecting" -> "연결이 끊겨 2초 후 재연결합니다…"
            "error" -> "연결 실패 — IP/포트와 Wi-Fi 컨버터 설정을 확인하세요."
            "disconnected" -> "연결 해제됨"
            else -> state
        }
        val running = state == "sim" || state == "connected" || state == "connecting" || state == "reconnecting"
        btnConnect.text = if (running) "연결 해제" else "연결"
        tvConnStatus.text = text
    }

    private fun refreshVehicleCount() {
        if (!isAdded || !::db.isInitialized || !::tvVehicleCount.isInitialized) return
        val count = db.listVehicles().size
        tvVehicleCount.text = "등록 차량 ${count}대"
    }

    // ------------------------------------------------------------------
    // 차량등록 관리
    // ------------------------------------------------------------------
    private fun showVehicleListDialog() {
        val ctx = context ?: return
        val view = layoutInflater.inflate(R.layout.dialog_vehicle_list, null)
        val rv = view.findViewById<RecyclerView>(R.id.rvVehicles)
        val tvNoVehicles = view.findViewById<TextView>(R.id.tvNoVehicles)
        val btnNew = view.findViewById<MaterialButton>(R.id.btnNewVehicle)
        val adapter = VehicleAdapter()
        rv.layoutManager = LinearLayoutManager(ctx)
        rv.adapter = adapter

        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle("차량등록 관리")
            .setView(view)
            .setNegativeButton("닫기", null)
            .create()

        fun refresh() {
            val list = db.listVehicles()
            adapter.setItems(list)
            tvNoVehicles.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            rv.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
            refreshVehicleCount()
        }

        adapter.onEdit = { v -> showVehicleEditDialog(v) { refresh() } }
        adapter.onDelete = { v -> confirmDeleteVehicle(v) { refresh() } }
        btnNew.setOnClickListener { showVehicleEditDialog(null) { refresh() } }
        refresh()
        dialog.show()
    }

    private fun showVehicleEditDialog(existing: Vehicle?, onDone: () -> Unit) {
        val ctx = context ?: return
        val view = layoutInflater.inflate(R.layout.dialog_vehicle_edit, null)
        val etPlate = view.findViewById<EditText>(R.id.etVPlate)
        val etCompany = view.findViewById<EditText>(R.id.etVCompany)
        val etItem = view.findViewById<EditText>(R.id.etVItem)
        val etCustomer = view.findViewById<EditText>(R.id.etVCustomer)
        val etDriver = view.findViewById<EditText>(R.id.etVDriver)
        val etManager = view.findViewById<EditText>(R.id.etVManager)
        val etTare = view.findViewById<EditText>(R.id.etVTare)
        val etPassengers = view.findViewById<EditText>(R.id.etVPassengers)
        val spDirection = view.findViewById<Spinner>(R.id.spVDirection)
        val etMemo = view.findViewById<EditText>(R.id.etVMemo)

        val dirAdapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_item, listOf("입고", "출고"))
        dirAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spDirection.adapter = dirAdapter

        if (existing != null) {
            etPlate.setText(existing.plate)
            etCompany.setText(existing.companyAffil)
            etItem.setText(existing.itemName)
            etCustomer.setText(existing.customer)
            etDriver.setText(existing.driver)
            etManager.setText(existing.manager)
            etTare.setText(if (existing.tareWeight > 0.0) fmtNum(existing.tareWeight) else "")
            etPassengers.setText(if (existing.passengers > 0) existing.passengers.toString() else "")
            spDirection.setSelection(if (existing.direction == "출고") 1 else 0)
            etMemo.setText(existing.memo)
        }

        val builder = MaterialAlertDialogBuilder(ctx)
            .setTitle(if (existing == null) "차량 등록" else "차량 수정")
            .setView(view)
            .setPositiveButton("저장", null)
            .setNegativeButton("취소", null)
        if (existing != null) builder.setNeutralButton("삭제", null)
        val dialog = builder.create()

        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val plate = etPlate.text.toString().trim()
                if (plate.isEmpty()) {
                    Toast.makeText(ctx, "차량번호를 입력하세요.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val dir = if (spDirection.selectedItemPosition == 1) "출고" else "입고"
                val v = Vehicle(
                    plate = plate,
                    companyAffil = etCompany.text.toString().trim(),
                    customer = etCustomer.text.toString().trim(),
                    itemName = etItem.text.toString().trim(),
                    driver = etDriver.text.toString().trim(),
                    manager = etManager.text.toString().trim(),
                    tareWeight = etTare.text.toString().trim().toDoubleOrNull() ?: 0.0,
                    passengers = etPassengers.text.toString().trim().toIntOrNull() ?: 0,
                    direction = dir,
                    memo = etMemo.text.toString().trim()
                )
                db.saveVehicle(v)
                Toast.makeText(ctx, "차량 $plate 저장했습니다.", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                onDone()
            }
            if (existing != null) {
                dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener {
                    confirmDeleteVehicle(existing) {
                        dialog.dismiss()
                        onDone()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun confirmDeleteVehicle(v: Vehicle, onDeleted: () -> Unit) {
        val ctx = context ?: return
        MaterialAlertDialogBuilder(ctx)
            .setTitle("차량 삭제")
            .setMessage("등록 차량 ${v.plate} 를 삭제할까요?")
            .setPositiveButton("삭제") { _, _ ->
                db.deleteVehicle(v.plate)
                onDeleted()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun toast(message: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }

    private fun fmtNum(v: Double): String {
        return DecimalFormat("#,##0.###", DecimalFormatSymbols(Locale.US)).format(v)
    }
}
