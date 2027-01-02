package kr.jbscale.ci200weighbridge

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 설정 탭 (v3.0.0) — 저울 1 · 저울 2 를 각각 독립된 카드로 설정하고, 납품용 기능을 더한다.
 *  1. **저울 1 설정** — 이름 · TCP 서버/클라이언트 · IP/포트 · 내 폰 IP · Device ID · 소수점 자리수 · F31=4 폴링 · 시뮬레이터 · 연결
 *     (v2.0.0 의 저장 키를 그대로 쓰므로 덮어 설치해도 기존 `14.5.175.83:45051` 설정이 살아 있다)
 *  2. **저울 2 설정** — 같은 항목 + `사용` 스위치 + 공유기 포트포워딩 팁 (`s2_*` 키로 완전 분리)
 *  3. **알림 설정** (v3.0.0) — 알림 사용 (화면 배너) · 진동 · 소리(짧은 비프) · 연결 끊김/수신 정지
 *  4. **업체 · 전표 브랜딩** (v3.0.0) — 앱 제목 · 상호 · A/S 전화 · 전표 제목을 저장해 앱 바 · 전표 · 공유 · CSV 에 바로 반영
 *  5. **운영 · 백업 · 앱 정보** (v3.0.0) — 화면 켜짐 유지 · 관리자 PIN 잠금 · 설정 JSON 백업/복원 · 앱 정보/A/S 전화
 *  6. **통신 모니터** — `저울 1` | `저울 2` 필터 pill · 로그 지우기 · 접기/펼치기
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

    // v3.0.0 — 알림 설정 카드
    private lateinit var swAlarmEnabled: SwitchCompat
    private lateinit var swAlarmVibrate: SwitchCompat
    private lateinit var swAlarmSound: SwitchCompat
    private lateinit var swAlarmConnLoss: SwitchCompat

    // v3.0.0 — 업체 · 전표 브랜딩 카드
    private lateinit var etBrandAppTitle: EditText
    private lateinit var etBrandCompany: EditText
    private lateinit var etBrandPhone: EditText
    private lateinit var etBrandTicketTitle: EditText
    private lateinit var btnSaveBranding: MaterialButton

    // v3.0.0 — 운영 · 백업 · 앱 정보 카드
    private lateinit var swKeepScreenOn: SwitchCompat
    private lateinit var swAdminPin: SwitchCompat
    private lateinit var btnLockNow: MaterialButton
    private lateinit var btnBackupSettings: MaterialButton
    private lateinit var btnRestoreSettings: MaterialButton
    private lateinit var tvAppInfoName: TextView
    private lateinit var tvAppInfoCompany: TextView
    private lateinit var btnCallAs: MaterialButton

    private var loadingExtra = false

    /** 설정 복원: JSON 파일 고르기(ActivityResultContracts.OpenDocument). */
    private val restoreLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onRestoreFileChosen(uri)
    }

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
        bindExtraCards(view)
        setupMonitorListeners()
        setupExtraListeners()
        loadExtraSettings()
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
        loadExtraSettings()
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

    // ------------------------------------------------------------------
    // v3.0.0 — 알림 설정 · 업체 브랜딩 · 운영/백업/앱 정보 카드
    // ------------------------------------------------------------------
    private fun bindExtraCards(view: View) {
        swAlarmEnabled = view.findViewById(R.id.swAlarmEnabled)
        swAlarmVibrate = view.findViewById(R.id.swAlarmVibrate)
        swAlarmSound = view.findViewById(R.id.swAlarmSound)
        swAlarmConnLoss = view.findViewById(R.id.swAlarmConnLoss)

        etBrandAppTitle = view.findViewById(R.id.etBrandAppTitle)
        etBrandCompany = view.findViewById(R.id.etBrandCompany)
        etBrandPhone = view.findViewById(R.id.etBrandPhone)
        etBrandTicketTitle = view.findViewById(R.id.etBrandTicketTitle)
        btnSaveBranding = view.findViewById(R.id.btnSaveBranding)

        swKeepScreenOn = view.findViewById(R.id.swKeepScreenOn)
        swAdminPin = view.findViewById(R.id.swAdminPin)
        btnLockNow = view.findViewById(R.id.btnLockNow)
        btnBackupSettings = view.findViewById(R.id.btnBackupSettings)
        btnRestoreSettings = view.findViewById(R.id.btnRestoreSettings)
        tvAppInfoName = view.findViewById(R.id.tvAppInfoName)
        tvAppInfoCompany = view.findViewById(R.id.tvAppInfoCompany)
        btnCallAs = view.findViewById(R.id.btnCallAs)
    }

    private fun setupExtraListeners() {
        swAlarmEnabled.setOnCheckedChangeListener { _, checked ->
            if (loadingExtra) return@setOnCheckedChangeListener
            db.setSetting("alarm_enabled", if (checked) "1" else "0")
        }
        swAlarmVibrate.setOnCheckedChangeListener { _, checked ->
            if (loadingExtra) return@setOnCheckedChangeListener
            db.setSetting("alarm_vibrate", if (checked) "1" else "0")
        }
        swAlarmSound.setOnCheckedChangeListener { _, checked ->
            if (loadingExtra) return@setOnCheckedChangeListener
            db.setSetting("alarm_sound", if (checked) "1" else "0")
        }
        swAlarmConnLoss.setOnCheckedChangeListener { _, checked ->
            if (loadingExtra) return@setOnCheckedChangeListener
            db.setSetting("alarm_conn_loss", if (checked) "1" else "0")
        }

        swKeepScreenOn.setOnCheckedChangeListener { _, checked ->
            if (loadingExtra) return@setOnCheckedChangeListener
            db.setSetting(MainActivity.KEY_KEEP_SCREEN_ON, if (checked) "1" else "0")
            (activity as? MainActivity)?.applyKeepScreenOn()
            toast(if (checked) "화면 켜짐 유지 켜짐" else "화면 켜짐 유지 꺼짐")
        }

        swAdminPin.setOnCheckedChangeListener { _, checked ->
            if (loadingExtra) return@setOnCheckedChangeListener
            if (checked) {
                promptNewAdminPin()
            } else {
                db.setSetting(AdminPin.KEY_ENABLED, "0")
                db.setSetting(AdminPin.KEY_CODE, "")
                updateLockButton()
                toast("관리자 PIN 잠금을 꺼습니다.")
            }
        }

        btnLockNow.setOnClickListener {
            (activity as? MainActivity)?.lockSettings()
        }
        btnSaveBranding.setOnClickListener { onSaveBrandingClicked() }
        btnBackupSettings.setOnClickListener { onBackupSettingsClicked() }
        btnRestoreSettings.setOnClickListener { onRestoreSettingsClicked() }
        btnCallAs.setOnClickListener { onCallAsClicked() }
    }

    /** 알림 · 브랜딩 · 운영 카드 값을 DB 최신값으로 다시 채운다(탭을 열 때 · 설정 복원 후). */
    private fun loadExtraSettings() {
        if (!isAdded || !::swAlarmEnabled.isInitialized) return
        val s = try {
            db.getSettings()
        } catch (e: Exception) {
            return
        }
        loadingExtra = true
        try {
            swAlarmEnabled.isChecked = s["alarm_enabled"] != "0"
            swAlarmVibrate.isChecked = s["alarm_vibrate"] != "0"
            swAlarmSound.isChecked = s["alarm_sound"] == "1"
            swAlarmConnLoss.isChecked = s["alarm_conn_loss"] != "0"
            swKeepScreenOn.isChecked = s[MainActivity.KEY_KEEP_SCREEN_ON] != "0"
            swAdminPin.isChecked = AdminPin.isLocked(s[AdminPin.KEY_ENABLED], s[AdminPin.KEY_CODE])

            val b = BrandingSettings.from(s)
            if (etBrandAppTitle.text.toString() != b.appTitle) etBrandAppTitle.setText(b.appTitle)
            if (etBrandCompany.text.toString() != b.company) etBrandCompany.setText(b.company)
            if (etBrandPhone.text.toString() != b.phone) etBrandPhone.setText(b.phone)
            if (etBrandTicketTitle.text.toString() != b.ticketTitle) etBrandTicketTitle.setText(b.ticketTitle)
            refreshAppInfo(b)
        } finally {
            loadingExtra = false
        }
        updateLockButton()
    }

    private fun updateLockButton() {
        if (!::btnLockNow.isInitialized) return
        btnLockNow.visibility = if (swAdminPin.isChecked) View.VISIBLE else View.GONE
    }

    /** `앱 정보 · A/S` — 버전 · 업체명 · 전화 버튼 글자를 현재 브랜딩으로 맞춘다. */
    private fun refreshAppInfo(b: BrandingSettings) {
        tvAppInfoName.text = "${b.appTitle} · 버전 ${AppInfo.VERSION_NAME} (${AppInfo.VERSION_CODE})"
        tvAppInfoCompany.text = b.company.ifBlank { "상호 없음 — 업체 · 전표 브랜딩에서 입력하세요" }
        val phone = b.phone.trim()
        btnCallAs.text = if (phone.isNotEmpty()) "A/S 전화 $phone" else "A/S 전화번호 없음"
        btnCallAs.isEnabled = phone.any { it.isDigit() }
    }

    private fun onSaveBrandingClicked() {
        val appTitle = etBrandAppTitle.text.toString().trim().ifEmpty { BrandingSettings.DEFAULT_APP_TITLE }
        val company = etBrandCompany.text.toString().trim()
        val phone = etBrandPhone.text.toString().trim()
        val ticketTitle = etBrandTicketTitle.text.toString().trim().ifEmpty { BrandingSettings.DEFAULT_TICKET_TITLE }
        etBrandAppTitle.setText(appTitle)
        etBrandTicketTitle.setText(ticketTitle)
        val values = LinkedHashMap<String, String>()
        values[BrandingSettings.KEY_APP_TITLE] = appTitle
        values[BrandingSettings.KEY_COMPANY] = company
        values[BrandingSettings.KEY_PHONE] = phone
        values[BrandingSettings.KEY_TICKET_TITLE] = ticketTitle
        db.setSettings(values)
        val act = activity as? MainActivity
        act?.applyBranding()
        refreshAppInfo(BrandingSettings.from(db.getSettings()))
        toast("업체 · 전표 브랜딩을 적용했습니다.")
    }

    private fun onCallAsClicked() {
        val ctx = context ?: return
        val phone = BrandingSettings.from(db.getSettings()).phone
        val number = phone.trim().filter { it.isDigit() || it == '+' }
        if (number.isEmpty()) {
            toast("A/S 전화번호가 없습니다 — 업체 · 전표 브랜딩에서 입력하세요.")
            return
        }
        try {
            // ACTION_DIAL 은 다이얼 화면만 열어 준다 — CALL_PHONE 권한이 필요 없다 (사용자가 통화 버튼을 누름)
            startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")))
        } catch (e: Exception) {
            toast("전화 앱을 열 수 없습니다.")
        }
    }

    // ------------------------------------------------------------------
    // 설정 JSON 백업 · 복원 (v3.0.0)
    // ------------------------------------------------------------------
    private fun onBackupSettingsClicked() {
        val ctx = context ?: return
        val now = System.currentTimeMillis()
        val json = SettingsBackupCodec.encode(db.getSettings(), version = AppInfo.VERSION_NAME, exportedAtMs = now)
        val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        val name = "CI600_settings_backup_${fmt.format(Date(now))}.json"
        val count = db.getSettings().count { it.value.isNotEmpty() }
        try {
            val file = FileShareHelper.writeText(ctx, name, json)
            if (FileShareHelper.share(ctx, file, "application/json", "설정 백업 공유")) {
                toast("설정 ${count}개 항목을 JSON 으로 백업했습니다.")
            } else {
                toast("공유 창을 열 수 없습니다.")
            }
        } catch (e: Exception) {
            toast("설정 백업 파일을 만들지 못했습니다.")
        }
    }

    private fun onRestoreSettingsClicked() {
        try {
            restoreLauncher.launch(arrayOf("application/json", "*/*"))
        } catch (e: Exception) {
            toast("파일 선택 창을 열 수 없습니다.")
        }
    }

    /** 고른 JSON 파일을 크기 제한하며 UTF-8 로 읽어 검증한 뒤, 확인을 받고 적용한다. */
    private fun onRestoreFileChosen(uri: Uri) {
        val ctx = context ?: return
        val text: String
        try {
            val bytes = ctx.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_BACKUP_FILE_BYTES) {
                        toast("파일이 너무 큽니다 — 설정 백업 JSON 이 아닙니다.")
                        return
                    }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            if (bytes == null) {
                toast("파일을 읽지 못했습니다.")
                return
            }
            text = String(bytes, Charsets.UTF_8)
        } catch (e: Exception) {
            toast("파일을 읽지 못했습니다.")
            return
        }

        val backup = try {
            SettingsBackupCodec.decode(text, WeighbridgeDb.DEFAULT_SETTINGS.keys)
        } catch (e: IllegalArgumentException) {
            toast("복원할 수 없습니다 — ${e.message ?: "올바른 설정 백업 JSON 이 아닙니다"}")
            return
        } catch (e: Exception) {
            toast("복원할 수 없습니다 — 올바른 설정 백업 JSON 이 아닙니다")
            return
        }
        if (backup.settings.isEmpty()) {
            toast("복원할 설정 항목이 없습니다.")
            return
        }
        val whenText = backup.exportedAt.ifBlank { "시각 없음" }
        val verText = backup.version.ifBlank { "버전 없음" }
        AlertDialog.Builder(ctx)
            .setTitle("설정 복원")
            .setMessage("백업 파일 ($whenText · v$verText)의 설정 ${backup.settings.size}개 항목으로 현재 설정을 덮어씁니다.\n계속할까요?")
            .setPositiveButton("복원") { _, _ -> applyRestoredBackup(backup) }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun applyRestoredBackup(backup: SettingsBackup) {
        if (!isAdded) return
        db.setSettings(backup.settings)
        // 저울 설정 카드 · 알림/브랜딩/운영 카드 · 앱 바 · 화면 유지 · 통신 채널을 바로 다시 읽는다
        cards.values.forEach { it.reloadFromDb() }
        loadExtraSettings()
        (activity as? MainActivity)?.onSettingsRestored()
        toast("설정 ${backup.settings.size}개 항목을 복원했습니다.")
    }

    // ------------------------------------------------------------------
    // 관리자 PIN 설정 (4자리 두 번 확인)
    // ------------------------------------------------------------------
    private fun promptNewAdminPin() {
        showPinInputDialog(
            title = "관리자 PIN 설정",
            message = "새 4자리 PIN 을 입력하세요.",
            onCancel = { revertAdminPinSwitch() }
        ) { first ->
            showPinInputDialog(
                title = "관리자 PIN 확인",
                message = "같은 PIN 을 한 번 더 입력하세요.",
                onCancel = { revertAdminPinSwitch() }
            ) { second ->
                if (first != second) {
                    toast("PIN 이 서로 다릅니다 — 다시 설정하세요.")
                    revertAdminPinSwitch()
                    return@showPinInputDialog
                }
                db.setSetting(AdminPin.KEY_CODE, first)
                db.setSetting(AdminPin.KEY_ENABLED, "1")
                (activity as? MainActivity)?.unlockSettingsForSession()
                loadingExtra = true
                swAdminPin.isChecked = true
                loadingExtra = false
                updateLockButton()
                toast("관리자 PIN 이 설정되었습니다. 설정 탭을 열 때 PIN 을 묻습니다.")
            }
        }
    }

    private fun revertAdminPinSwitch() {
        if (!::swAdminPin.isInitialized) return
        loadingExtra = true
        swAdminPin.isChecked = false
        loadingExtra = false
        updateLockButton()
    }

    /** 4자리 숫자 PIN 입력 대화상자. 확인을 누르면 [onEntered], 취소·바깥 터치로 닫으면 [onCancel]. */
    private fun showPinInputDialog(
        title: String,
        message: String,
        onCancel: () -> Unit,
        onEntered: (String) -> Unit
    ) {
        val ctx = context ?: return
        val density = resources.displayMetrics.density
        val et = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(AdminPin.LENGTH))
            hint = "4자리 PIN"
            gravity = Gravity.CENTER
            textSize = 22f
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
        }
        val container = FrameLayout(ctx).apply {
            setPadding((24 * density).toInt(), (10 * density).toInt(), (24 * density).toInt(), 0)
            addView(et, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        var handled = false
        val dlg = AlertDialog.Builder(ctx)
            .setTitle(title)
            .setMessage(message)
            .setView(container)
            .setPositiveButton("확인", null)
            .setNegativeButton("취소") { _, _ ->
                handled = true
                onCancel()
            }
            .setOnCancelListener {
                if (!handled) {
                    handled = true
                    onCancel()
                }
            }
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val code = et.text.toString().trim()
                if (!AdminPin.isValid(code)) {
                    et.error = "숫자 4자리로 입력하세요"
                    return@setOnClickListener
                }
                handled = true
                dlg.dismiss()
                onEntered(code)
            }
            et.requestFocus()
        }
        dlg.show()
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

        /** 설정 복원 뒤 이 저울 카드의 입력칸을 DB 값으로 다시 채운다. */
        fun reloadFromDb() {
            if (!isAdded) return
            loadSettings()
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

        /** 설정 복원으로 읽을 백업 JSON 파일 최대 크기(바이트). 한글 UTF-8 여유를 둑 1MB — 실제 검증은 [SettingsBackupCodec.MAX_JSON_CHARS]. */
        private const val MAX_BACKUP_FILE_BYTES = 1024 * 1024
    }
}
