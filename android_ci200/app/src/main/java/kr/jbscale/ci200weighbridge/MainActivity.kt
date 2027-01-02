package kr.jbscale.ci200weighbridge

import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.bottomnavigation.BottomNavigationView

/**
 * v3.0.0 — CI-600 모니터 상용 납품 에디션.
 *
 *  - 하단 3탭: **모니터** | **기록** | **설정**
 *  - 흰 상단 앱 바: 설정의 업체 브랜딩([BrandingSettings.appTitle]) 제목 + 연결 배지(`2/2 연결` · `1/2 연결` · `연결 안 됨`)
 *  - 저울 1 · 저울 2 를 각각 독립된 [ScaleChannel] 로 운영한다(통신·폴링·명령·ACK·로그·설정 키가 완전히 분리).
 *  - `화면 켜짐 유지`(`keep_screen_on`) 가 켜져 있으면 [WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON].
 *  - `관리자 PIN 잠금`(`admin_pin_enabled`) 이 켜져 있으면 `설정` 탭을 열기 전에 4자리 PIN 을 묻는다.
 *    한 번 풀면 앱을 끄거나 잠금 버튼을 누를 때까지 유지된다.
 */
class MainActivity : AppCompatActivity() {

    lateinit var db: WeighbridgeDb
        private set

    private lateinit var connPill: TextView
    private lateinit var tvAppTitle: TextView
    private lateinit var bottomNav: BottomNavigationView

    private lateinit var monitorFrag: MonitorFragment
    private lateinit var historyFrag: HistoryFragment
    private lateinit var settingsFrag: SettingsFragment

    private val mainHandler = Handler(Looper.getMainLooper())
    private val frameListeners = ArrayList<(Int, Ci200Frame) -> Unit>()
    private val stateListeners = ArrayList<(Int, String) -> Unit>()
    private val monitorListeners = ArrayList<() -> Unit>()

    /** 이번 앱 실행에서 설정 탭 잠금을 한 번 풀었는가. 앱을 끄거나 `잠그기` 를 누르면 다시 잠긴다. */
    private var settingsUnlocked = false

    lateinit var channel1: ScaleChannel
        private set
    lateinit var channel2: ScaleChannel
        private set

    /** 설정·화면에서 쓰는 저울 목록 (순서: 저울 1, 저울 2). */
    val channels: List<ScaleChannel> get() = listOf(channel1, channel2)

    fun channel(index: Int): ScaleChannel = if (index == ScaleConfig.SCALE2) channel2 else channel1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = WeighbridgeDb(applicationContext)
        setContentView(R.layout.activity_main)

        connPill = findViewById(R.id.connPill)
        tvAppTitle = findViewById(R.id.tvAppTitle)
        bottomNav = findViewById(R.id.bottomNav)

        channel1 = ScaleChannel(
            index = ScaleConfig.SCALE1,
            db = db,
            mainHandler = mainHandler,
            onFrameCallback = { i, frame -> onChannelFrame(i, frame) },
            onStateCallback = { i, state -> onChannelState(i, state) },
            onMonitorCallback = { notifyMonitor() }
        )
        channel2 = ScaleChannel(
            index = ScaleConfig.SCALE2,
            db = db,
            mainHandler = mainHandler,
            onFrameCallback = { i, frame -> onChannelFrame(i, frame) },
            onStateCallback = { i, state -> onChannelState(i, state) },
            onMonitorCallback = { notifyMonitor() }
        )

        monitorFrag = findOrAdd("monitor", MonitorFragment()) as MonitorFragment
        historyFrag = findOrAdd("history", HistoryFragment()) as HistoryFragment
        settingsFrag = findOrAdd("settings", SettingsFragment()) as SettingsFragment

        bottomNav.setOnItemSelectedListener { item ->
            val index = when (item.itemId) {
                R.id.nav_history -> TAB_HISTORY
                R.id.nav_settings -> TAB_SETTINGS
                else -> TAB_MONITOR
            }
            if (index == TAB_SETTINGS && isSettingsLocked()) {
                // 잠겨 있으면 설정 탭을 보여 주지 않고 PIN 부터 묻는다 (선택은 이전 탭 그대로)
                promptAdminPin()
                return@setOnItemSelectedListener false
            }
            showTab(index)
            true
        }
        showTab(TAB_MONITOR)
        bottomNav.selectedItemId = R.id.nav_monitor

        applyBranding()
        applyKeepScreenOn()
        restartAll()
    }

    private fun findOrAdd(tag: String, fragment: Fragment): Fragment {
        val existing = supportFragmentManager.findFragmentByTag(tag)
        if (existing != null) return existing
        supportFragmentManager.beginTransaction()
            .add(R.id.fragmentContainer, fragment, tag)
            .commitNow()
        return fragment
    }

    fun showTab(index: Int) {
        val fragments = arrayListOf<Fragment>(monitorFrag, historyFrag, settingsFrag)
        val idx = index.coerceIn(0, fragments.size - 1)
        val target = fragments[idx]
        val tx = supportFragmentManager.beginTransaction()
        for (f in fragments) {
            if (f === target) tx.show(f) else tx.hide(f)
        }
        tx.commitAllowingStateLoss()
        when (idx) {
            TAB_HISTORY -> historyFrag.onShown()
            TAB_SETTINGS -> settingsFrag.onShown()
            else -> monitorFrag.onShown()
        }
    }

    /** 모니터 화면의 '연결 설정' 배너 버튼에서 설정 탭으로 이동할 때(PIN 잠금은 그대로 거친다). */
    fun openSettingsTab() {
        bottomNav.selectedItemId = R.id.nav_settings
    }

    // ------------------------------------------------------------------
    // v3.0.0 — 브랜딩 · 화면 켜짐 유지 · 관리자 PIN 잠금
    // ------------------------------------------------------------------

    /** 설정의 `brand_*` 를 읽어 상단 앱 바 제목을 바로 맞춘다. */
    fun applyBranding() {
        if (!::tvAppTitle.isInitialized || !::db.isInitialized) return
        val b = BrandingSettings.from(db.getSettings())
        if (tvAppTitle.text.toString() != b.appTitle) tvAppTitle.text = b.appTitle
    }

    /** 지금 설정의 브랜딩 스냅샷(전표·공유·CSV 용). */
    fun currentBranding(): BrandingSettings = BrandingSettings.from(db.getSettings())

    /** `keep_screen_on` 에 따라 화면 켜짐 유지를 켜거나 끈다. */
    fun applyKeepScreenOn() {
        val on = try {
            db.getBool(KEY_KEEP_SCREEN_ON, true)
        } catch (e: Exception) {
            true
        }
        if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /** 설정 탭이 지금 잠겨 있는가. (잠금 켜짐 + 4자리 PIN 있음 + 아직 안 풂) */
    fun isSettingsLocked(): Boolean {
        if (settingsUnlocked) return false
        return try {
            AdminPin.isLocked(db.getSetting(AdminPin.KEY_ENABLED), db.getSetting(AdminPin.KEY_CODE))
        } catch (e: Exception) {
            false
        }
    }

    /** 이번 실행 동안 설정 잠금을 푼 상태로 표시한다(PIN 설정 직후 등). */
    fun unlockSettingsForSession() {
        settingsUnlocked = true
    }

    /** `잠그기` — 설정 잠금을 다시 걸고 모니터 탭으로 돌아간다. */
    fun lockSettings() {
        settingsUnlocked = false
        bottomNav.selectedItemId = R.id.nav_monitor
        Toast.makeText(this, "설정 탭을 잠갔습니다.", Toast.LENGTH_SHORT).show()
    }

    /** 설정 탭을 열기 전에 4자리 PIN 을 묻는다. 맞으면 설정 탭으로 이동한다. */
    private fun promptAdminPin() {
        val stored = try {
            (db.getSetting(AdminPin.KEY_CODE) ?: "").trim()
        } catch (e: Exception) {
            ""
        }
        val et = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(AdminPin.LENGTH))
            hint = "4자리 PIN"
            gravity = Gravity.CENTER
            textSize = 22f
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
        }
        val container = FrameLayout(this).apply {
            setPadding(dp(24), dp(10), dp(24), 0)
            addView(et, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("관리자 PIN")
            .setMessage("설정 탭을 열려면 4자리 PIN 을 입력하세요.")
            .setView(container)
            .setPositiveButton("확인", null)
            .setNegativeButton("취소", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val code = et.text.toString().trim()
                if (code == stored) {
                    dlg.dismiss()
                    settingsUnlocked = true
                    bottomNav.selectedItemId = R.id.nav_settings
                } else {
                    et.error = "PIN 이 올바르지 않습니다"
                    et.text.clear()
                }
            }
            et.requestFocus()
            dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        }
        dlg.show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** 설정 복원 직후: 브랜딩·화면 유지·통신 채널을 새 설정으로 다시 불러온다. */
    fun onSettingsRestored() {
        applyBranding()
        applyKeepScreenOn()
        restartAll()
    }

    // ------------------------------------------------------------------
    // 채널 제어 (설정 화면에서 채널별/전체)
    // ------------------------------------------------------------------
    fun restartChannel(index: Int) {
        channel(index).restart()
        updatePill()
    }

    fun stopChannel(index: Int) {
        channel(index).stop()
        updatePill()
    }

    /** 두 채널 모두 설정을 다시 읽고 소스를 (재)시작한다. */
    fun restartAll() {
        channel1.restart()
        channel2.restart()
        updatePill()
    }

    /** 소스를 건드리지 않고 표시용 설정(이름·소수 자리수 등)만 다시 읽는다. */
    fun refreshConfigs() {
        channels.forEach { it.refreshConfig() }
        updatePill()
    }

    // ------------------------------------------------------------------
    // 리스너
    // ------------------------------------------------------------------
    fun addFrameListener(l: (Int, Ci200Frame) -> Unit) {
        if (!frameListeners.contains(l)) frameListeners.add(l)
    }

    fun removeFrameListener(l: (Int, Ci200Frame) -> Unit) {
        frameListeners.remove(l)
    }

    fun addStateListener(l: (Int, String) -> Unit) {
        if (!stateListeners.contains(l)) stateListeners.add(l)
    }

    fun removeStateListener(l: (Int, String) -> Unit) {
        stateListeners.remove(l)
    }

    fun addMonitorListener(l: () -> Unit) {
        if (!monitorListeners.contains(l)) monitorListeners.add(l)
    }

    fun removeMonitorListener(l: () -> Unit) {
        monitorListeners.remove(l)
    }

    private fun notifyMonitor() {
        for (l in ArrayList(monitorListeners)) {
            try {
                l()
            } catch (e: Exception) {
                // 리스너 오류 무시
            }
        }
    }

    private fun onChannelFrame(index: Int, frame: Ci200Frame) {
        for (l in ArrayList(frameListeners)) {
            try {
                l(index, frame)
            } catch (e: Exception) {
                // 리스너 오류 무시
            }
        }
    }

    private fun onChannelState(index: Int, state: String) {
        updatePill()
        for (l in ArrayList(stateListeners)) {
            try {
                l(index, state)
            } catch (e: Exception) {
                // 리스너 오류 무시
            }
        }
    }

    /** 상단 연결 배지: 켜 둔 저울 중 살아 있는 대수 — ● 2/2 연결(초록) / ● 1/2 연결(호박) / ● 연결 안 됨(회색·빨강) */
    private fun updatePill() {
        if (!::connPill.isInitialized || !::channel1.isInitialized || !::channel2.isInitialized) return
        val enabled = channels.filter { it.config.enabled }
        val total = enabled.size
        val live = enabled.count { it.isLive }
        val anyConnecting = enabled.any {
            it.sourceState == "listening" || it.sourceState == "connecting" || it.sourceState == "reconnecting"
        }
        val allError = enabled.isNotEmpty() && enabled.all { it.sourceState == "error" }

        val text: String
        val bgRes: Int
        val textRes: Int
        when {
            total > 0 && live == total -> {
                text = "● ${live}/${total} 연결"
                bgRes = R.color.pill_ok_bg
                textRes = R.color.pill_ok_text
            }
            live > 0 -> {
                text = "● ${live}/${total} 연결"
                bgRes = R.color.pill_warn_bg
                textRes = R.color.pill_warn_text
            }
            anyConnecting -> {
                text = "● 연결 중"
                bgRes = R.color.pill_warn_bg
                textRes = R.color.pill_warn_text
            }
            allError -> {
                text = "● 연결 안 됨"
                bgRes = R.color.pill_err_bg
                textRes = R.color.pill_err_text
            }
            else -> {
                text = "● 연결 안 됨"
                bgRes = R.color.pill_off_bg
                textRes = R.color.pill_off_text
            }
        }
        connPill.text = text
        connPill.setTextColor(ContextCompat.getColor(this, textRes))
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.RECTANGLE
        bg.cornerRadius = 14f * resources.displayMetrics.density
        bg.setColor(ContextCompat.getColor(this, bgRes))
        connPill.background = bg
        val px = resources.displayMetrics.density
        connPill.setPadding((10f * px).toInt(), (5f * px).toInt(), (10f * px).toInt(), (5f * px).toInt())
    }

    override fun onDestroy() {
        channel1.shutdown()
        channel2.shutdown()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        const val TAB_MONITOR = 0
        const val TAB_HISTORY = 1
        const val TAB_SETTINGS = 2

        /** `화면 켜짐 유지` 설정 키 (기본 "1" 켜짐). */
        const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
    }
}
