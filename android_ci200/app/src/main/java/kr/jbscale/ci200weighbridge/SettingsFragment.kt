package kr.jbscale.ci200weighbridge

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import java.util.Locale

/**
 * 설정 탭 (v2.1.0) — 저울 1 · 저울 2 를 각각 독립된 카드로 설정한다.
 *  1. **저울 1 설정** — 이름 · TCP 서버/클라이언트 · IP/포트 · 내 폰 IP · Device ID · 소수점 자리수 · F31=4 폴링 · 시뮬레이터 · 연결
 *     (v2.0.0 의 저장 키를 그대로 쓰므로 덮어 설치해도 기존 `14.5.175.83:45051` 설정이 살아 있다)
 *  2. **저울 2 설정** — 같은 항목 + `사용` 스위치 + 공유기 포트포워딩 팁 (`s2_*` 키로 완전 분리)
 *  3. **통신 모니터** — `저울 1` | `저울 2` 필터 pill · 로그 지우기 · 접기/펼치기
 */
class SettingsFragment : Fragment() {

    private lateinit var db: WeighbridgeDb

    private lateinit var tvMonitorSummary: TextView
    private lateinit var svMonitorLog: ScrollView
    private lateinit var tvMonitorLog: TextView
    private lateinit var btnClearLog: MaterialButton
    private lateinit var btnToggleMonitor: MaterialButton
    private lateinit var monitorBody: View
    private lateinit var btnSaveSettings: MaterialButton
    private lateinit var btnFilter1: TextView
    private lateinit var btnFilter2: TextView

    private var monitorExpanded = true
    private var monitorChannel = ScaleConfig.SCALE1
    private val cards = LinkedHashMap<Int, ScaleSettingsCard>()

    private val decimalLabels = listOf(
        "자동(저울 맞춤)",
        "0자리 (1,234)",
        "1자리 (1,234.5)",
        "2자리 (1,234.56)",
        "3자리 (1,234.567)"
    )
    private val decimalValues = listOf(WeightFormat.AUTO, "0", "1", "2", "3")

    // v2.2.1 — 저울별 요청 간격 선택지 (저장 키: poll_interval_ms / s2_poll_interval_ms)
    private val pollLabels = listOf(
        "0.3초 (300ms)",
        "0.5초 (500ms · 권장)",
        "1초 (1000ms)"
    )
    private val pollValues = listOf(300L, 500L, 1000L)

    private val stateListener: (Int, String) -> Unit = { index, state ->
        cards[index]?.updateConnStatus(state)
    }
    private val monitorListener: () -> Unit = { renderMonitor(false) }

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
        inflateScaleCards(view)
        setupMonitorListeners()
        act.addStateListener(stateListener)
        act.addMonitorListener(monitorListener)
        updateConnStatuses(act)
        selectMonitorChannel(monitorChannel, render = false)
        renderMonitor(true)
        applyMonitorExpanded()
    }

    override fun onDestroyView() {
        val act = activity as? MainActivity
        act?.removeStateListener(stateListener)
        act?.removeMonitorListener(monitorListener)
        cards.clear()
        super.onDestroyView()
    }

    fun onShown() {
        if (!isAdded || view == null || !::db.isInitialized || cards.isEmpty()) return
        val act = activity as? MainActivity
        refreshMyIps(false)
        cards.values.forEach { it.syncEnabledFromDb() }
        updateConnStatuses(act)
        cards.values.forEach { it.refreshDecimalHint() }
        renderMonitor(true)
    }

    private fun bindViews(view: View) {
        tvMonitorSummary = view.findViewById(R.id.tvMonitorSummary)
        svMonitorLog = view.findViewById(R.id.svMonitorLog)
        tvMonitorLog = view.findViewById(R.id.tvMonitorLog)
        btnClearLog = view.findViewById(R.id.btnClearLog)
        btnToggleMonitor = view.findViewById(R.id.btnToggleMonitor)
        monitorBody = view.findViewById(R.id.monitorBody)
        btnSaveSettings = view.findViewById(R.id.btnSaveSettings)
        btnFilter1 = view.findViewById(R.id.btnFilter1)
        btnFilter2 = view.findViewById(R.id.btnFilter2)
    }

    private fun inflateScaleCards(view: View) {
        for (index in listOf(ScaleConfig.SCALE1, ScaleConfig.SCALE2)) {
            val slot = view.findViewById<LinearLayout>(
                if (index == ScaleConfig.SCALE1) R.id.scale1SettingsSlot else R.id.scale2SettingsSlot
            )
            val cardView = layoutInflater.inflate(R.layout.view_scale_settings, slot, false)
            slot.addView(cardView)
            val card = ScaleSettingsCard(index, cardView)
            cards[index] = card
            card.bindAndLoad()
        }
    }

    private fun setupMonitorListeners() {
        btnFilter1.setOnClickListener { selectMonitorChannel(ScaleConfig.SCALE1, render = true) }
        btnFilter2.setOnClickListener { selectMonitorChannel(ScaleConfig.SCALE2, render = true) }
        btnClearLog.setOnClickListener {
            (activity as? MainActivity)?.channel(monitorChannel)?.clearMonitor()
            renderMonitor(true)
        }
        btnToggleMonitor.setOnClickListener {
            monitorExpanded = !monitorExpanded
            applyMonitorExpanded()
        }
        btnSaveSettings.setOnClickListener { saveAll() }
    }

    private fun selectMonitorChannel(index: Int, render: Boolean) {
        monitorChannel = if (index == ScaleConfig.SCALE2) ScaleConfig.SCALE2 else ScaleConfig.SCALE1
        styleFilter(btnFilter1, monitorChannel == ScaleConfig.SCALE1)
        styleFilter(btnFilter2, monitorChannel == ScaleConfig.SCALE2)
        if (render) renderMonitor(true)
    }

    private fun styleFilter(tv: TextView, selected: Boolean) {
        tv.setBackgroundResource(if (selected) R.drawable.bg_filter_on else R.drawable.bg_filter_off)
        tv.setTextColor(ContextCompat.getColor(requireContext(), if (selected) R.color.white else R.color.text_secondary))
    }

    private fun applyMonitorExpanded() {
        if (!::monitorBody.isInitialized) return
        monitorBody.visibility = if (monitorExpanded) View.VISIBLE else View.GONE
        btnToggleMonitor.text = if (monitorExpanded) "접기" else "펼치기"
    }

    private fun updateConnStatuses(act: MainActivity?) {
        val current = act ?: activity as? MainActivity ?: return
        for ((index, card) in cards) {
            card.updateConnStatus(current.channel(index).sourceState)
        }
    }

    private fun refreshMyIps(showToast: Boolean) {
        if (!isAdded) return
        val ip = NetworkUtils.currentWifiIpv4()
        val iface = NetworkUtils.wifiInterfaceName()
        val text = when {
            ip != null && iface != null -> "내 폰 IP: $ip ($iface)"
            ip != null -> "내 폰 IP: $ip"
            else -> "내 폰 IP: Wi-Fi 연결 없음"
        }
        for (card in cards.values) card.setMyIpText(text)
        if (showToast) {
            toast(if (ip != null) "내 폰 IP: $ip" else "Wi-Fi에 연결된 상태가 아닙니다.")
        }
    }

    private fun saveAll() {
        val values = LinkedHashMap<String, String>()
        for (card in cards.values) {
            values.putAll(card.saveAll())
        }
        db.setSettings(values)
        toast("설정을 저장했습니다.")
        (activity as? MainActivity)?.restartAll()
    }

    private fun renderMonitor(force: Boolean) {
        if (!isAdded || !::tvMonitorLog.isInitialized) return
        val act = activity as? MainActivity ?: return
        if (!force && !isVisible) return
        val ch = act.channel(monitorChannel)
        tvMonitorSummary.text = ch.monitorLastRxText()
        val entries = ch.monitorSnapshot()
        val tail = if (entries.size > MONITOR_MAX_LINES) entries.subList(entries.size - MONITOR_MAX_LINES, entries.size) else entries
        tvMonitorLog.text = if (tail.isEmpty()) {
            "(아직 수신된 데이터가 없습니다)"
        } else {
            tail.joinToString("\n") { "${it.time} ${it.text}" }
        }
        svMonitorLog.post { svMonitorLog.fullScroll(View.FOCUS_DOWN) }
    }

    private fun toast(message: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------------
    // 저울 한 대 설정 카드 (view_scale_settings.xml)
    // ------------------------------------------------------------------
    private inner class ScaleSettingsCard(val index: Int, root: View) {

        private val tvCardTitle: TextView = root.findViewById(R.id.tvCardTitle)
        private val swEnabled: SwitchCompat = root.findViewById(R.id.swEnabled)
        private val etLabel: EditText = root.findViewById(R.id.etLabel)
        private val rgTcpMode: RadioGroup = root.findViewById(R.id.rgTcpMode)
        private val rbModeServer: RadioButton = root.findViewById(R.id.rbModeServer)
        private val rbModeClient: RadioButton = root.findViewById(R.id.rbModeClient)
        private val tvMyIp: TextView = root.findViewById(R.id.tvMyIp)
        private val btnRefreshIp: MaterialButton = root.findViewById(R.id.btnRefreshIp)
        private val tvIpHint: TextView = root.findViewById(R.id.tvIpHint)
        private val rowListenPort: View = root.findViewById(R.id.rowListenPort)
        private val rowClientTarget: View = root.findViewById(R.id.rowClientTarget)
        private val etListenPort: EditText = root.findViewById(R.id.etListenPort)
        private val etHost: EditText = root.findViewById(R.id.etHost)
        private val etPort: EditText = root.findViewById(R.id.etPort)
        private val etDeviceId: EditText = root.findViewById(R.id.etDeviceId)
        private val spDecimalPlaces: Spinner = root.findViewById(R.id.spDecimalPlaces)
        private val tvDecimalHint: TextView = root.findViewById(R.id.tvDecimalHint)
        private val spPollInterval: Spinner = root.findViewById(R.id.spPollInterval)
        private val swCommandModePoll: SwitchCompat = root.findViewById(R.id.swCommandModePoll)
        private val swSim: SwitchCompat = root.findViewById(R.id.swSim)
        private val btnConnect: MaterialButton = root.findViewById(R.id.btnConnect)
        private val tvConnStatus: TextView = root.findViewById(R.id.tvConnStatus)
        private val tvPortForwardTip: TextView = root.findViewById(R.id.tvPortForwardTip)

        private val defaults: ScaleConfig = ScaleConfig.defaults(index)
        private var loading = false
        private var decimalPosition = 0
        private var pollPosition = 0
        private var pollValueMs: Long = defaults.pollIntervalMs

        fun bindAndLoad() {
            // 저울 1 은 항상 사용(모니터에 표시), 저울 2 만 '사용' 스위치를 보여준다
            swEnabled.visibility = if (index == ScaleConfig.SCALE2) View.VISIBLE else View.GONE
            tvPortForwardTip.visibility = if (index == ScaleConfig.SCALE2) View.VISIBLE else View.GONE
            etListenPort.hint = defaults.serverPort.toString()
            etPort.hint = defaults.port.toString()
            etLabel.hint = defaults.label
            rbModeServer.text = if (index == ScaleConfig.SCALE2) {
                "TCP 서버 — 폰이 수신 대기 (저울 2 NetEye 가 Client일 때 · 기본)"
            } else {
                "TCP 서버 — 폰이 수신 대기 (NetEye가 Client일 때 · 기본)"
            }
            setupDecimalSpinner()
            setupPollIntervalSpinner()
            setupListeners()
            loadSettings()
        }

        private fun loadSettings() {
            loading = true
            val s = db.getSettings()
            val cfg = ScaleConfig.from(s, index)
            tvCardTitle.text = "${cfg.label} 설정"
            etLabel.setText(cfg.label)
            swEnabled.isChecked = cfg.enabled
            val server = cfg.isTcpServerMode
            rbModeServer.isChecked = server
            rbModeClient.isChecked = !server
            etListenPort.setText(cfg.serverPort.toString())
            etHost.setText(cfg.host)
            etPort.setText(cfg.port.toString())
            swSim.isChecked = cfg.simMode
            val dp = cfg.decimalPlaces.uppercase(Locale.US)
            decimalPosition = decimalValues.indexOf(dp).let { if (it >= 0) it else 0 }
            spDecimalPlaces.setSelection(decimalPosition, false)
            etDeviceId.setText(cfg.deviceId)
            swCommandModePoll.isChecked = cfg.commandModePoll
            // 저장된 요청 간격을 그대로 살린다 (목록에 없는 예전 값도 그대로 유지)
            pollValueMs = cfg.pollIntervalMs
            pollPosition = nearestPollPosition(cfg.pollIntervalMs)
            spPollInterval.setSelection(pollPosition, false)
            loading = false
            updateModeVisibility()
            refreshDecimalHint()
        }

        private fun nearestPollPosition(ms: Long): Int {
            val exact = pollValues.indexOf(ms)
            if (exact >= 0) return exact
            var best = 0
            var bestDiff = Long.MAX_VALUE
            for (i in pollValues.indices) {
                val diff = kotlin.math.abs(pollValues[i] - ms)
                if (diff < bestDiff) {
                    bestDiff = diff
                    best = i
                }
            }
            return best
        }

        /** 요청 간격 스피너: 바꾸는 즉시 DB 에 저장하고 그 저울의 폴링에 바로 적용한다. */
        private fun setupPollIntervalSpinner() {
            loading = true
            val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, pollLabels)
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            spPollInterval.adapter = adapter
            spPollInterval.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (loading) return
                    val value = pollValues.getOrElse(position) { pollValues[0] }
                    if (value == pollValueMs && position == pollPosition) return
                    pollPosition = position
                    pollValueMs = value
                    db.setSetting(ScaleConfig.key(index, "poll_interval_ms"), value.toString())
                    (activity as? MainActivity)?.channel(index)?.onPollIntervalChanged()
                    toast("${currentLabel()} 요청 간격: ${pollLabels.getOrElse(position) { pollLabels[0] }}")
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }

        /** 소수점 자리수 스피너: 바꾸는 즉시 DB 에 저장해 모니터 화면에 바로 반영되게 한다. */
        private fun setupDecimalSpinner() {
            loading = true
            val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, decimalLabels)
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            spDecimalPlaces.adapter = adapter
            spDecimalPlaces.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (loading) return
                    if (position == decimalPosition) return
                    decimalPosition = position
                    val value = decimalValues.getOrElse(position) { WeightFormat.AUTO }
                    db.setSetting(ScaleConfig.key(index, "decimal_places"), value)
                    refreshDecimalHint()
                    (activity as? MainActivity)?.refreshConfigs()
                    toast("${currentLabel()} 소수점 자리수: ${decimalLabels.getOrElse(position) { decimalLabels[0] }}")
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }

        fun refreshDecimalHint() {
            if (!isAdded) return
            val detected = (db.getSetting(ScaleConfig.key(index, "detected_decimals")) ?: "0").trim()
                .toIntOrNull()?.coerceIn(0, WeightFormat.MAX_DECIMALS) ?: 0
            tvDecimalHint.text = "자동(저울 맞춤)은 이 저울 표시의 소수 자리수를 그대로 따라갑니다. (현재 감지 ${detected}자리)"
        }

        private fun setupListeners() {
            rgTcpMode.setOnCheckedChangeListener { _, checkedId ->
                if (loading) return@setOnCheckedChangeListener
                val server = checkedId == R.id.rbModeServer
                db.setSetting(ScaleConfig.key(index, "conn_mode"), if (server) "SERVER" else "CLIENT")
                saveConnection()
                updateModeVisibility()
                val act = activity as? MainActivity
                if (act != null && !swSim.isChecked && isWifiRunning(act.channel(index).sourceState)) {
                    act.restartChannel(index)
                }
            }
            btnRefreshIp.setOnClickListener { refreshMyIps(true) }
            swSim.setOnCheckedChangeListener { _, isChecked ->
                if (loading) return@setOnCheckedChangeListener
                db.setSetting(ScaleConfig.key(index, "sim_mode"), if (isChecked) "1" else "0")
                if (!isChecked) saveConnection()
                toast(
                    if (isChecked) "${currentLabel()} 시뮬레이터 모드로 전환합니다."
                    else "${currentLabel()} 시뮬레이터를 끄고 원격 연결을 시작합니다."
                )
                (activity as? MainActivity)?.restartChannel(index)
            }
            swCommandModePoll.setOnCheckedChangeListener { _, isChecked ->
                if (loading) return@setOnCheckedChangeListener
                db.setSetting(ScaleConfig.key(index, "command_mode_poll"), if (isChecked) "1" else "0")
                // 재연결 없이 바로 그 저울의 폴링을 시작/중지한다
                (activity as? MainActivity)?.channel(index)?.onPollSettingChanged()
                val interval = ScaleConfig.clampPollMs(db.getSetting(ScaleConfig.key(index, "poll_interval_ms")))
                toast(
                    if (isChecked) "${currentLabel()} F31=4 명령 모드: ${interval}ms 마다 중량을 자동 요청합니다."
                    else "${currentLabel()} 중량 자동 요청을 껐습니다."
                )
            }
            swEnabled.setOnCheckedChangeListener { _, isChecked ->
                if (loading) return@setOnCheckedChangeListener
                db.setSetting(ScaleConfig.key(index, "enabled"), if (isChecked) "1" else "0")
                toast(if (isChecked) "${currentLabel()} 사용 — 모니터에 표시하고 연결합니다." else "${currentLabel()} 사용 안 함 — 모니터에서 숨깁니다.")
                (activity as? MainActivity)?.restartChannel(index)
            }
            btnConnect.setOnClickListener { onConnectClicked() }
        }

        private fun currentLabel(): String {
            val typed = etLabel.text.toString().trim()
            return if (typed.isNotEmpty()) typed else defaults.label
        }

        private fun listenPortValue(): Int {
            return (etListenPort.text.toString().trim().toIntOrNull() ?: defaults.serverPort).coerceIn(1, 65535)
        }

        private fun saveConnection() {
            val server = rbModeServer.isChecked
            val listenPort = listenPortValue()
            var host = etHost.text.toString().trim()
            if (index == ScaleConfig.SCALE1 && host.isEmpty()) host = defaults.host
            val port = (etPort.text.toString().trim().toIntOrNull() ?: defaults.port).coerceIn(1, 65535)
            etListenPort.setText(listenPort.toString())
            val values = LinkedHashMap<String, String>()
            values[ScaleConfig.key(index, "conn_mode")] = if (server) "SERVER" else "CLIENT"
            values[ScaleConfig.key(index, "server_port")] = listenPort.toString()
            values[ScaleConfig.key(index, "host")] = host
            values[ScaleConfig.key(index, "port")] = port.toString()
            db.setSettings(values)
        }

        private fun updateModeVisibility() {
            val server = rbModeServer.isChecked
            rowListenPort.visibility = if (server) View.VISIBLE else View.GONE
            rowClientTarget.visibility = if (server) View.GONE else View.VISIBLE
            tvIpHint.text = if (server) {
                "NetEye 설정의 Client Mode Target(Server) IP 에 위 내 폰 IP 를, Target Port 에 수신 대기 포트(${listenPortValue()})를 입력하세요."
            } else {
                "클라이언트 모드에서는 폰이 NetEye 의 WAN IP:Listen Port 로 직접 접속합니다. (NetEye가 Server 모드일 때)"
            }
        }

        /** 저울 2 '사용' 스위치를 DB 최신값과 맞춘다 (탭을 다시 열 때). */
        fun syncEnabledFromDb() {
            if (index != ScaleConfig.SCALE2) return
            val raw = try {
                db.getSetting(ScaleConfig.key(index, "enabled"))
            } catch (e: Exception) {
                null
            } ?: "1"
            val checked = raw.trim() == "1"
            if (swEnabled.isChecked != checked) {
                loading = true
                swEnabled.isChecked = checked
                loading = false
            }
        }

        fun setMyIpText(text: String) {
            if (tvMyIp.text.toString() != text) tvMyIp.text = text
        }

        /** 이 카드의 모든 값을 저장하고, 저장한 키-값 맵을 돌려준다. */
        fun saveAll(): Map<String, String> {
            val label = etLabel.text.toString().trim().ifEmpty { defaults.label }
            etLabel.setText(label)
            tvCardTitle.text = "$label 설정"
            val deviceId = Ci200Protocol.normalizeDeviceId(etDeviceId.text?.toString())
            etDeviceId.setText(deviceId)
            saveConnection()
            val values = LinkedHashMap<String, String>()
            values[ScaleConfig.key(index, "label")] = label
            values[ScaleConfig.key(index, "device_id")] = deviceId
            values[ScaleConfig.key(index, "command_mode_poll")] = if (swCommandModePoll.isChecked) "1" else "0"
            values[ScaleConfig.key(index, "decimal_places")] =
                decimalValues.getOrElse(spDecimalPlaces.selectedItemPosition) { WeightFormat.AUTO }
            values[ScaleConfig.key(index, "sim_mode")] = if (swSim.isChecked) "1" else "0"
            values[ScaleConfig.key(index, "poll_interval_ms")] = pollValueMs.toString()
            if (index == ScaleConfig.SCALE2) {
                values[ScaleConfig.key(index, "enabled")] = if (swEnabled.isChecked) "1" else "0"
            }
            return values
        }

        fun updateConnStatus(state: String) {
            if (!isAdded) return
            val act = activity as? MainActivity
            val ch = act?.channel(index)
            if (index == ScaleConfig.SCALE2 && !swEnabled.isChecked) {
                btnConnect.isEnabled = false
                btnConnect.text = "연결"
                tvConnStatus.text = "사용 안 함 — '사용'을 켜면 다시 연결합니다."
                return
            }
            btnConnect.isEnabled = true
            val serverMode = rbModeServer.isChecked
            val text = when (state) {
                "sim" -> "시뮬레이터 동작 중 — '연결'을 누르면 시뮬레이터를 끄고 원격 연결로 전환합니다."
                "listening" -> {
                    val ip = NetworkUtils.chooseBestIpv4(NetworkUtils.listIpv4()) ?: "폰 IP 확인 필요"
                    val p = ch?.activeListenPort ?: listenPortValue()
                    "서버 대기 중 — 포트 $p 에서 NetEye 접속을 기다립니다. (내 폰 IP $ip → NetEye Target IP)"
                }
                "connected" -> {
                    val peer = ch?.sourcePeer ?: ""
                    if (serverMode && ch?.isTcpServerMode != false) {
                        "NetEye 접속됨${if (peer.isNotEmpty()) " ($peer)" else ""} — 데이터 수신 중"
                    } else {
                        "연결됨 — ${etHost.text.toString().trim()} : ${etPort.text.toString().trim()}"
                    }
                }
                "connecting" -> "연결 중…"
                "reconnecting" -> "연결이 끊겨 2초 후 다시 연결합니다…"
                "error" -> if (serverMode) "오류 — 포트 ${listenPortValue()} 를 열지 못했습니다. 잠시 후 다시 시도합니다."
                else "연결 실패 — IP/포트와 Wi-Fi 컨버터 설정을 확인하세요."
                "disabled" -> "사용 안 함 — '사용'을 켜면 다시 연결합니다."
                "disconnected" -> if (!serverMode && etHost.text.toString().trim().isEmpty()) {
                    "NetEye IP 를 입력한 뒤 '연결'을 누르세요."
                } else {
                    "연결 해제됨"
                }
                else -> state
            }
            btnConnect.text = when {
                state == "sim" -> "Wi-Fi 연결"
                isWifiRunning(state) -> "연결 해제"
                else -> "연결"
            }
            tvConnStatus.text = text
        }

        private fun isWifiRunning(state: String): Boolean {
            return state == "connected" || state == "listening" || state == "connecting" || state == "reconnecting"
        }

        private fun onConnectClicked() {
            val act = activity as? MainActivity ?: return
            val ch = act.channel(index)
            val state = ch.sourceState
            if (state == "sim") {
                // 시뮬레이터를 끄고 곧바로 Wi-Fi/LTE 연결로 전환 (sim_mode=0 저장)
                if (swSim.isChecked) {
                    swSim.isChecked = false
                } else {
                    saveConnection()
                    act.restartChannel(index)
                }
                return
            }
            if (isWifiRunning(state)) {
                act.stopChannel(index)
                toast("${currentLabel()} 연결을 해제했습니다.")
                return
            }
            // 연결 전 시뮬레이터가 켜져 있으면 자동으로 끄고 저장한다
            if (swSim.isChecked) {
                loading = true
                swSim.isChecked = false
                loading = false
            }
            db.setSetting(ScaleConfig.key(index, "sim_mode"), "0")
            saveConnection()
            act.restartChannel(index)
            toast(
                if (rbModeServer.isChecked) "${currentLabel()} TCP 서버 대기 시작 — 포트 ${listenPortValue()}"
                else "${currentLabel()} TCP 클라이언트 접속 시작 — ${etHost.text.toString().trim()}:${etPort.text.toString().trim()}"
            )
        }
    }

    companion object {
        private const val MONITOR_MAX_LINES = 25
    }
}
