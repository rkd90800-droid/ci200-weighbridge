package kr.jbscale.ci200weighbridge

import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.bottomnavigation.BottomNavigationView

/**
 * v2.1.0 — 저울 2대 동시 모니터.
 *
 * 저울 1 · 저울 2 를 각각 독립된 [ScaleChannel] 로 운영한다(통신·폴링·명령·ACK·로그·설정 키가 완전히 분리).
 * 상단 연결 배지는 켜 둔 저울 중 몇 대가 살아 있는지 `2/2 연결` · `1/2 연결` · `연결 안 됨` 으로 요약한다.
 */
class MainActivity : AppCompatActivity() {

    lateinit var db: WeighbridgeDb
        private set

    private lateinit var connPill: TextView
    private lateinit var bottomNav: BottomNavigationView

    private lateinit var monitorFrag: MonitorFragment
    private lateinit var settingsFrag: SettingsFragment

    private val mainHandler = Handler(Looper.getMainLooper())
    private val frameListeners = ArrayList<(Int, Ci200Frame) -> Unit>()
    private val stateListeners = ArrayList<(Int, String) -> Unit>()
    private val monitorListeners = ArrayList<() -> Unit>()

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
        settingsFrag = findOrAdd("settings", SettingsFragment()) as SettingsFragment

        bottomNav.setOnItemSelectedListener { item ->
            val index = when (item.itemId) {
                R.id.nav_settings -> 1
                else -> 0
            }
            showTab(index)
            true
        }
        showTab(0)
        bottomNav.selectedItemId = R.id.nav_monitor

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
        val fragments = arrayListOf<Fragment>(monitorFrag, settingsFrag)
        val idx = index.coerceIn(0, fragments.size - 1)
        val target = fragments[idx]
        val tx = supportFragmentManager.beginTransaction()
        for (f in fragments) {
            if (f === target) tx.show(f) else tx.hide(f)
        }
        tx.commitAllowingStateLoss()
        when (idx) {
            1 -> settingsFrag.onShown()
            else -> monitorFrag.onShown()
        }
    }

    /** 모니터 화면의 '연결 설정' 배너 버튼에서 설정 탭으로 이동할 때. */
    fun openSettingsTab() {
        bottomNav.selectedItemId = R.id.nav_settings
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
}
