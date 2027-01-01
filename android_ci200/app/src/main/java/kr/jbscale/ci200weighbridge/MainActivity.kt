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

class MainActivity : AppCompatActivity() {

    lateinit var db: WeighbridgeDb
        private set

    private lateinit var connPill: TextView
    private lateinit var bottomNav: BottomNavigationView

    private lateinit var weighFrag: WeighFragment
    private lateinit var waitingFrag: WaitingFragment
    private lateinit var doneFrag: DoneFragment
    private lateinit var settingsFrag: SettingsFragment

    private val mainHandler = Handler(Looper.getMainLooper())
    private val frameListeners = ArrayList<(Ci200Frame) -> Unit>()
    private val stateListeners = ArrayList<(String) -> Unit>()

    @Volatile
    var latestFrame: Ci200Frame? = null
        private set

    var sourceState: String = "disconnected"
        private set

    var isSimMode: Boolean = true
        private set

    private var simulator: Ci200Simulator? = null
    private var tcpClient: Ci200TcpClient? = null
    private var sourceGen = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = WeighbridgeDb(applicationContext)
        setContentView(R.layout.activity_main)

        connPill = findViewById(R.id.connPill)
        bottomNav = findViewById(R.id.bottomNav)

        weighFrag = findOrAdd("weigh", WeighFragment()) as WeighFragment
        waitingFrag = findOrAdd("waiting", WaitingFragment()) as WaitingFragment
        doneFrag = findOrAdd("done", DoneFragment()) as DoneFragment
        settingsFrag = findOrAdd("settings", SettingsFragment()) as SettingsFragment

        bottomNav.setOnItemSelectedListener { item ->
            val index = when (item.itemId) {
                R.id.nav_weigh -> 0
                R.id.nav_waiting -> 1
                R.id.nav_done -> 2
                R.id.nav_settings -> 3
                else -> 0
            }
            showTab(index)
            true
        }
        showTab(0)
        bottomNav.selectedItemId = R.id.nav_weigh

        restartSource()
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
        val fragments = arrayListOf<Fragment>(weighFrag, waitingFrag, doneFrag, settingsFrag)
        val idx = index.coerceIn(0, fragments.size - 1)
        val target = fragments[idx]
        val tx = supportFragmentManager.beginTransaction()
        for (f in fragments) {
            if (f === target) tx.show(f) else tx.hide(f)
        }
        tx.commitAllowingStateLoss()
        when (idx) {
            1 -> waitingFrag.onShown()
            2 -> doneFrag.onShown()
            3 -> settingsFrag.onShown()
            else -> weighFrag.onShown()
        }
    }

    fun openSecondWeighing(record: Weighing) {
        bottomNav.selectedItemId = R.id.nav_weigh
        showTab(0)
        weighFrag.loadSecondWeighing(record)
    }

    fun notifyDataChanged() {
        if (isAddedFragment(waitingFrag)) waitingFrag.reload()
        if (isAddedFragment(doneFrag)) doneFrag.reload()
    }

    private fun isAddedFragment(f: Fragment): Boolean {
        return f.isAdded && f.view != null
    }

    fun addFrameListener(l: (Ci200Frame) -> Unit) {
        if (!frameListeners.contains(l)) frameListeners.add(l)
    }

    fun removeFrameListener(l: (Ci200Frame) -> Unit) {
        frameListeners.remove(l)
    }

    fun addStateListener(l: (String) -> Unit) {
        if (!stateListeners.contains(l)) stateListeners.add(l)
    }

    fun removeStateListener(l: (String) -> Unit) {
        stateListeners.remove(l)
    }

    // ------------------------------------------------------------------
    // CI-200 데이터 소스 (시뮬레이터 또는 Wi-Fi TCP)
    // ------------------------------------------------------------------
    fun restartSource() {
        val s = db.getSettings()
        isSimMode = s["sim_mode"] == "1"
        val host = (s["tcp_host"] ?: "192.168.1.100").trim().ifEmpty { "192.168.1.100" }
        val port = (s["tcp_port"] ?: "4001").trim().toIntOrNull() ?: 4001

        sourceGen++
        val gen = sourceGen
        stopSourcesOnly()
        latestFrame = null
        setSourceState("connecting")

        if (isSimMode) {
            val sim = Ci200Simulator(
                onFrame = { frame -> onFrameFromSource(gen, frame) },
                onState = { state -> onStateFromSource(gen, state) }
            )
            simulator = sim
            sim.start()
        } else {
            val client = Ci200TcpClient(
                host = host,
                port = port,
                onFrame = { frame -> onFrameFromSource(gen, frame) },
                onState = { state -> onStateFromSource(gen, state) }
            )
            tcpClient = client
            client.start()
        }
    }

    fun stopSource() {
        sourceGen++
        stopSourcesOnly()
        latestFrame = null
        setSourceState("disconnected")
    }

    private fun stopSourcesOnly() {
        val sim = simulator
        simulator = null
        sim?.stop()
        val tcp = tcpClient
        tcpClient = null
        tcp?.stop()
    }

    private fun onFrameFromSource(gen: Int, frame: Ci200Frame) {
        mainHandler.post {
            if (gen != sourceGen) return@post
            latestFrame = frame
            for (l in ArrayList(frameListeners)) l(frame)
        }
    }

    private fun onStateFromSource(gen: Int, state: String) {
        mainHandler.post {
            if (gen != sourceGen) return@post
            setSourceState(state)
        }
    }

    private fun setSourceState(state: String) {
        sourceState = state
        updatePill(state)
        for (l in ArrayList(stateListeners)) l(state)
    }

    private fun updatePill(state: String) {
        val text: String
        val colorRes: Int
        when (state) {
            "sim" -> {
                text = "SIM"
                colorRes = R.color.orange_sim
            }
            "connected" -> {
                text = "Wi-Fi 연결됨"
                colorRes = R.color.green_ok
            }
            "connecting", "reconnecting" -> {
                text = "연결 중…"
                colorRes = R.color.gray_conn
            }
            "error" -> {
                text = "연결 실패"
                colorRes = R.color.red_conn
            }
            "disconnected" -> {
                text = "끊김"
                colorRes = R.color.red_conn
            }
            else -> {
                text = "대기"
                colorRes = R.color.gray_conn
            }
        }
        connPill.text = text
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.RECTANGLE
        bg.cornerRadius = 14f * resources.displayMetrics.density
        bg.setColor(ContextCompat.getColor(this, colorRes))
        connPill.background = bg
    }

    override fun onDestroy() {
        sourceGen++
        stopSourcesOnly()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
