package kr.jbscale.ci200weighbridge

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Weighing(
    val id: Long = 0L,
    val ticketNo: String = "",
    val seqNo: Int = 0,
    val weighDate: String = "",
    val firstTime: String = "",
    val secondTime: String = "",
    val vehicleNo: String = "",
    val companyAffil: String = "",
    val itemName: String = "",
    val customer: String = "",
    val driver: String = "",
    val manager: String = "",
    val passengers: Int = 0,
    val direction: String = "입고",
    val firstWeight: Double = 0.0,
    val secondWeight: Double = 0.0,
    val lossKg: Double = 0.0,
    val lossPct: Double = 0.0,
    val netWeight: Double = 0.0,
    val unitPrice: Double = 0.0,
    val amount: Long = 0L,
    val memo: String = "",
    val singleShot: Boolean = false,
    val status: String = WeighbridgeDb.STATUS_WAITING,
    val unstableFlag: Boolean = false,
    val unit: String = "kg"
)

data class Vehicle(
    val plate: String = "",
    val companyAffil: String = "",
    val customer: String = "",
    val itemName: String = "",
    val driver: String = "",
    val manager: String = "",
    val tareWeight: Double = 0.0,
    val passengers: Int = 0,
    val direction: String = "입고",
    val memo: String = "",
    val updatedAt: String = ""
)

data class WeighInput(
    val vehicleNo: String,
    val weight: Double,
    val companyAffil: String = "",
    val itemName: String = "",
    val customer: String = "",
    val driver: String = "",
    val manager: String = "",
    val passengers: Int = 0,
    val direction: String = "입고",
    val lossKg: Double = 0.0,
    val lossPct: Double = 0.0,
    val unitPrice: Double = 0.0,
    val memo: String = "",
    val unstable: Boolean = false,
    val unit: String = "kg"
)

/**
 * 계근 SQLite 데이터베이스 (Android 내장 SQLiteOpenHelper).
 *
 * 테이블: weighings / vehicles / settings / graph_samples(v1.0.8)
 *  - 1차 계량 -> status WAITING
 *  - 2차 계량 -> status DONE, 실중량(|1차-2차| - 감량(kg)) 계산
 *  - 1회(단발) 계량 -> second_weight=0, single_shot=1, status DONE
 *  - 2차->1차 복귀(reopenToWaiting) -> WAITING
 *  - graph_samples: 1분·10분 기록 주기의 그래프 표본만 저장(실시간 모드는 메모리만)
 */
class WeighbridgeDb(context: Context) : SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    private val dateTimeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA)
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)
    private val dayFormat = SimpleDateFormat("yyyyMMdd", Locale.KOREA)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS weighings (
                id              INTEGER PRIMARY KEY AUTOINCREMENT,
                ticket_no       TEXT NOT NULL DEFAULT '',
                seq_no          INTEGER NOT NULL DEFAULT 0,
                weigh_date      TEXT NOT NULL DEFAULT '',
                first_time      TEXT NOT NULL DEFAULT '',
                second_time     TEXT NOT NULL DEFAULT '',
                vehicle_no      TEXT NOT NULL DEFAULT '',
                company_affil   TEXT NOT NULL DEFAULT '',
                item_name       TEXT NOT NULL DEFAULT '',
                customer        TEXT NOT NULL DEFAULT '',
                driver          TEXT NOT NULL DEFAULT '',
                manager         TEXT NOT NULL DEFAULT '',
                passengers      INTEGER NOT NULL DEFAULT 0,
                direction       TEXT NOT NULL DEFAULT '입고',
                first_weight    REAL NOT NULL DEFAULT 0,
                second_weight   REAL NOT NULL DEFAULT 0,
                loss_kg         REAL NOT NULL DEFAULT 0,
                loss_pct        REAL NOT NULL DEFAULT 0,
                net_weight      REAL NOT NULL DEFAULT 0,
                unit_price      REAL NOT NULL DEFAULT 0,
                amount          INTEGER NOT NULL DEFAULT 0,
                memo            TEXT NOT NULL DEFAULT '',
                single_shot     INTEGER NOT NULL DEFAULT 0,
                status          TEXT NOT NULL DEFAULT 'WAITING',
                unstable_flag   INTEGER NOT NULL DEFAULT 0,
                unit            TEXT NOT NULL DEFAULT 'kg',
                created_at      TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS vehicles (
                plate           TEXT PRIMARY KEY,
                company_affil   TEXT NOT NULL DEFAULT '',
                customer        TEXT NOT NULL DEFAULT '',
                item_name       TEXT NOT NULL DEFAULT '',
                driver          TEXT NOT NULL DEFAULT '',
                manager         TEXT NOT NULL DEFAULT '',
                tare_weight     REAL NOT NULL DEFAULT 0,
                passengers      INTEGER NOT NULL DEFAULT 0,
                direction       TEXT NOT NULL DEFAULT '입고',
                memo            TEXT NOT NULL DEFAULT '',
                updated_at      TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS settings (
                key   TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_weighings_status ON weighings(status)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_weighings_vehicle ON weighings(vehicle_no)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_weighings_first_time ON weighings(first_time)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_weighings_second_time ON weighings(second_time)")
        ensureGraphSamplesTable(db)
        ensureMeasurementsTable(db)
        seedSettings(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 최초 버전. 이후 스키마 변경 시 여기에 ALTER TABLE 마이그레이션을 추가한다.
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        migrateSettingsV2(db)
        ensureDeviceIdSetting(db)
        ensureGraphSamplesTable(db)
        ensureMeasurementsTable(db)
    }

    /**
     * v3.0.0: 측정 기록 테이블을 만든다 (비파괴 마이그레이션).
     * 기존 weighings · vehicles · settings · graph_samples 테이블은 건드리지 않고 CREATE TABLE IF NOT EXISTS 만 한다.
     * DB_VERSION 도 올리지 않아 덮어 설치(업그레이드) 때 기존 저장 설정·기록이 그대로 남는다.
     */
    private fun ensureMeasurementsTable(db: SQLiteDatabase) {
        try {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS measurements (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "ts_ms INTEGER NOT NULL, " +
                    "memo TEXT, " +
                    "s1_label TEXT, s1_value TEXT, s1_status TEXT, " +
                    "s2_label TEXT, s2_value TEXT, s2_status TEXT, " +
                    "total_value TEXT, total_unit TEXT, total_status TEXT)"
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_measurements_ts ON measurements(ts_ms)")
        } catch (e: Exception) {
            // 측정 기록 테이블 생성 실패가 앱 실행을 막지 않는다
        }
    }

    /**
     * v1.0.8: 1분·10분 기록 주기 표본 테이블을 만든다 (비파괴 마이그레이션).
     * 기존 weighings · vehicles · settings 테이블은 건드리지 않고 CREATE TABLE IF NOT EXISTS 만 한다.
     */
    private fun ensureGraphSamplesTable(db: SQLiteDatabase) {
        try {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS graph_samples (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "interval_mode TEXT NOT NULL, " +
                    "ts_ms INTEGER NOT NULL, " +
                    "weight REAL NOT NULL)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_graph_samples_mode_ts " +
                    "ON graph_samples(interval_mode, ts_ms)"
            )
        } catch (e: Exception) {
            // 그래프 표본 테이블 생성 실패가 앱 실행을 막지 않는다
        }
    }

    /** v1.0.3: 원격 영점 명령에 쓰는 CI-200 Device ID(F26) 설정이 없으면 기본값 "00" 을 넣는다. */
    private fun ensureDeviceIdSetting(db: SQLiteDatabase) {
        try {
            if (getRawSetting(db, "device_id") == null) {
                putRawSetting(db, "device_id", "00")
            }
        } catch (e: Exception) {
            // 기본값 보완 실패가 앱 실행을 막지 않는다
        }
    }

    /**
     * v1(클라이언트 전용, 192.168.1.100:4001) → v2(서버/클라이언트 겸용, NetEye S4101WD 기본값).
     * 이미 새 값으로 바꾼 사용자는 건드리지 않고, 옛 기본값 그대로인 경우에만 새 기본값으로 옮긴다.
     */
    private fun migrateSettingsV2(db: SQLiteDatabase) {
        try {
            val schema = db.rawQuery("SELECT value FROM settings WHERE key=?", arrayOf("settings_schema")).use { c ->
                if (c.moveToFirst()) c.getString(0) ?: "" else ""
            }
            if (schema == "2") return
            db.beginTransaction()
            try {
                val oldHost = getRawSetting(db, "tcp_host")
                val oldPort = getRawSetting(db, "tcp_port")
                if (getRawSetting(db, "tcp_mode") == null) {
                    putRawSetting(db, "tcp_mode", "SERVER")
                }
                if (getRawSetting(db, "tcp_listen_port") == null) {
                    putRawSetting(db, "tcp_listen_port", "4001")
                }
                // v1 기본값(192.168.1.100:4001)이면 사용자가 주소를 입력한 적이 없으므로 NetEye 기본값으로 채운다
                if (oldHost == null || oldHost.isEmpty() || oldHost == "192.168.1.100") {
                    putRawSetting(db, "tcp_host", "10.11.105.123")
                }
                if (oldPort == null || oldPort.isEmpty() || (oldPort == "4001" && oldHost == "192.168.1.100")) {
                    putRawSetting(db, "tcp_port", "5051")
                }
                putRawSetting(db, "settings_schema", "2")
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } catch (e: Exception) {
            // 설정 마이그레이션 실패가 앱 실행을 막지는 않는다
        }
    }

    private fun getRawSetting(db: SQLiteDatabase, key: String): String? {
        db.rawQuery("SELECT value FROM settings WHERE key=?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) return c.getString(0) ?: ""
        }
        return null
    }

    private fun putRawSetting(db: SQLiteDatabase, key: String, value: String) {
        val cv = ContentValues()
        cv.put("key", key)
        cv.put("value", value)
        db.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun seedSettings(db: SQLiteDatabase) {
        for ((k, v) in DEFAULT_SETTINGS) {
            val cv = ContentValues()
            cv.put("key", k)
            cv.put("value", v)
            db.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    // ------------------------------------------------------------------
    // 설정 (key-value)
    // ------------------------------------------------------------------
    @Synchronized
    fun getSettings(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        out.putAll(DEFAULT_SETTINGS)
        readableDatabase.rawQuery("SELECT key, value FROM settings", null).use { c ->
            while (c.moveToNext()) {
                val k = c.getString(0)
                val v = c.getString(1)
                if (k != null) out[k] = v ?: ""
            }
        }
        return out
    }

    @Synchronized
    fun getSetting(key: String): String? {
        readableDatabase.rawQuery("SELECT value FROM settings WHERE key=?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return DEFAULT_SETTINGS[key]
    }

    @Synchronized
    fun setSetting(key: String, value: String) {
        val cv = ContentValues()
        cv.put("key", key)
        cv.put("value", value)
        writableDatabase.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun setSettings(values: Map<String, String>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for ((k, v) in values) {
                val cv = ContentValues()
                cv.put("key", k)
                cv.put("value", v)
                db.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getBool(key: String, default: Boolean = false): Boolean {
        val v = (getSetting(key) ?: return default).trim().lowercase()
        return v == "1" || v == "true" || v == "yes" || v == "on" || v == "y"
    }

    // ------------------------------------------------------------------
    // 측정 기록 (measurements) — v3.0.0
    // ------------------------------------------------------------------
    /** 지금 화면의 스냅샷(측정 기록) 하나를 저장한다. 저장된 row id (실패 시 -1). */
    @Synchronized
    fun insertMeasurement(record: MeasurementRecord): Long {
        return try {
            val cv = ContentValues()
            cv.put("ts_ms", record.tsMs)
            cv.put("memo", record.memo)
            cv.put("s1_label", record.s1Label)
            cv.put("s1_value", record.s1Value)
            cv.put("s1_status", record.s1Status)
            cv.put("s2_label", record.s2Label)
            cv.put("s2_value", record.s2Value)
            cv.put("s2_status", record.s2Status)
            cv.put("total_value", record.totalValue)
            cv.put("total_unit", record.totalUnit)
            cv.put("total_status", record.totalStatus)
            writableDatabase.insert("measurements", null, cv)
        } catch (e: Exception) {
            -1L
        }
    }

    /** 모든 측정 기록을 최신 순으로 읽는다. */
    @Synchronized
    fun listMeasurements(): List<MeasurementRecord> {
        val out = ArrayList<MeasurementRecord>()
        try {
            readableDatabase.rawQuery(
                "SELECT id, ts_ms, memo, s1_label, s1_value, s1_status, s2_label, s2_value, s2_status, " +
                    "total_value, total_unit, total_status FROM measurements ORDER BY ts_ms DESC, id DESC",
                null
            ).use { c ->
                while (c.moveToNext()) out.add(cursorToMeasurement(c))
            }
        } catch (e: Exception) {
            // 읽기 실패는 빈 목록으로 처리한다
        }
        return out
    }

    @Synchronized
    fun getMeasurement(id: Long): MeasurementRecord? {
        try {
            readableDatabase.rawQuery(
                "SELECT id, ts_ms, memo, s1_label, s1_value, s1_status, s2_label, s2_value, s2_status, " +
                    "total_value, total_unit, total_status FROM measurements WHERE id=?",
                arrayOf(id.toString())
            ).use { c ->
                if (c.moveToNext()) return cursorToMeasurement(c)
            }
        } catch (e: Exception) {
            // 읽기 실패
        }
        return null
    }

    /** 기록 하나의 메모를 고친다. */
    @Synchronized
    fun updateMeasurementMemo(id: Long, memo: String): Boolean {
        return try {
            val cv = ContentValues()
            cv.put("memo", memo.trim())
            writableDatabase.update("measurements", cv, "id=?", arrayOf(id.toString())) > 0
        } catch (e: Exception) {
            false
        }
    }

    /** 기록 하나를 지운다. */
    @Synchronized
    fun deleteMeasurement(id: Long): Boolean {
        return try {
            writableDatabase.delete("measurements", "id=?", arrayOf(id.toString())) > 0
        } catch (e: Exception) {
            false
        }
    }

    /** 저장된 측정 기록을 모두 지운다. 지운 건수를 돌려준다. */
    @Synchronized
    fun deleteAllMeasurements(): Int {
        return try {
            writableDatabase.delete("measurements", null, null)
        } catch (e: Exception) {
            0
        }
    }

    private fun cursorToMeasurement(c: Cursor): MeasurementRecord {
        return MeasurementRecord(
            id = c.getLong(0),
            tsMs = c.getLong(1),
            memo = c.getString(2) ?: "",
            s1Label = c.getString(3) ?: "",
            s1Value = c.getString(4) ?: "",
            s1Status = c.getString(5) ?: "",
            s2Label = c.getString(6) ?: "",
            s2Value = c.getString(7) ?: "",
            s2Status = c.getString(8) ?: "",
            totalValue = c.getString(9) ?: "",
            totalUnit = c.getString(10) ?: "kg",
            totalStatus = c.getString(11) ?: ""
        )
    }

    // ------------------------------------------------------------------
    // 그래프 표본 (graph_samples) — 1분·10분 기록 주기만 저장 (v1.0.8)
    // ------------------------------------------------------------------
    /** 표본 하나를 저장한다. 실시간(REALTIME)은 메모리만 쓰므로 여기 넣지 않는다. */
    @Synchronized
    fun insertGraphSample(mode: String, tsMs: Long, weight: Double) {
        if (!weight.isFinite()) return
        val cv = ContentValues()
        cv.put("interval_mode", mode)
        cv.put("ts_ms", tsMs)
        cv.put("weight", weight)
        writableDatabase.insert("graph_samples", null, cv)
    }

    /** 한 주기의 저장된 표본을 오래된 순으로 읽는다 (앱 시작·주기 전환 시 추세 복원). */
    @Synchronized
    fun loadGraphSamples(mode: String): List<WeightSample> {
        val out = ArrayList<WeightSample>()
        try {
            readableDatabase.rawQuery(
                "SELECT ts_ms, weight FROM graph_samples WHERE interval_mode=? ORDER BY ts_ms ASC, id ASC",
                arrayOf(mode)
            ).use { c ->
                while (c.moveToNext()) {
                    val ts = c.getLong(0)
                    val w = c.getDouble(1)
                    if (w.isFinite()) out.add(WeightSample(ts, w))
                }
            }
        } catch (e: Exception) {
            // 읽기 실패는 빈 추세로 처리한다
        }
        return out
    }

    /** 한 주기의 저장 표본을 모두 지운다 (초기화 버튼 — 지금 고른 주기만). */
    @Synchronized
    fun deleteGraphSamples(mode: String): Int {
        return try {
            writableDatabase.delete("graph_samples", "interval_mode=?", arrayOf(mode))
        } catch (e: Exception) {
            0
        }
    }

    /**
     * 오래된 표본을 정리한다 — [retentionMs] 보다 오래된 행과 최신 [maxRows] 개를 넘는 행을 지운다.
     * 값이 0 이하인 기준은 적용하지 않는다.
     */
    @Synchronized
    fun pruneGraphSamples(mode: String, retentionMs: Long, maxRows: Int, nowMs: Long = System.currentTimeMillis()) {
        val db = writableDatabase
        try {
            if (retentionMs > 0L) {
                db.delete(
                    "graph_samples",
                    "interval_mode=? AND ts_ms<?",
                    arrayOf(mode, (nowMs - retentionMs).toString())
                )
            }
            if (maxRows > 0) {
                db.execSQL(
                    "DELETE FROM graph_samples WHERE interval_mode=? AND id NOT IN (" +
                        "SELECT id FROM graph_samples WHERE interval_mode=? ORDER BY ts_ms DESC, id DESC LIMIT ?)",
                    arrayOf(mode, mode, maxRows)
                )
            }
        } catch (e: Exception) {
            // 정리 실패가 기록을 막지 않는다
        }
    }

    // ------------------------------------------------------------------
    // 내부 헬퍼
    // ------------------------------------------------------------------
    private fun cursorToWeighing(c: Cursor): Weighing {
        return Weighing(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            ticketNo = c.getString(c.getColumnIndexOrThrow("ticket_no")) ?: "",
            seqNo = c.getInt(c.getColumnIndexOrThrow("seq_no")),
            weighDate = c.getString(c.getColumnIndexOrThrow("weigh_date")) ?: "",
            firstTime = c.getString(c.getColumnIndexOrThrow("first_time")) ?: "",
            secondTime = c.getString(c.getColumnIndexOrThrow("second_time")) ?: "",
            vehicleNo = c.getString(c.getColumnIndexOrThrow("vehicle_no")) ?: "",
            companyAffil = c.getString(c.getColumnIndexOrThrow("company_affil")) ?: "",
            itemName = c.getString(c.getColumnIndexOrThrow("item_name")) ?: "",
            customer = c.getString(c.getColumnIndexOrThrow("customer")) ?: "",
            driver = c.getString(c.getColumnIndexOrThrow("driver")) ?: "",
            manager = c.getString(c.getColumnIndexOrThrow("manager")) ?: "",
            passengers = c.getInt(c.getColumnIndexOrThrow("passengers")),
            direction = c.getString(c.getColumnIndexOrThrow("direction")) ?: "입고",
            firstWeight = c.getDouble(c.getColumnIndexOrThrow("first_weight")),
            secondWeight = c.getDouble(c.getColumnIndexOrThrow("second_weight")),
            lossKg = c.getDouble(c.getColumnIndexOrThrow("loss_kg")),
            lossPct = c.getDouble(c.getColumnIndexOrThrow("loss_pct")),
            netWeight = c.getDouble(c.getColumnIndexOrThrow("net_weight")),
            unitPrice = c.getDouble(c.getColumnIndexOrThrow("unit_price")),
            amount = c.getLong(c.getColumnIndexOrThrow("amount")),
            memo = c.getString(c.getColumnIndexOrThrow("memo")) ?: "",
            singleShot = c.getInt(c.getColumnIndexOrThrow("single_shot")) != 0,
            status = c.getString(c.getColumnIndexOrThrow("status")) ?: STATUS_WAITING,
            unstableFlag = c.getInt(c.getColumnIndexOrThrow("unstable_flag")) != 0,
            unit = c.getString(c.getColumnIndexOrThrow("unit")) ?: "kg"
        )
    }

    private fun cursorToVehicle(c: Cursor): Vehicle {
        return Vehicle(
            plate = c.getString(c.getColumnIndexOrThrow("plate")) ?: "",
            companyAffil = c.getString(c.getColumnIndexOrThrow("company_affil")) ?: "",
            customer = c.getString(c.getColumnIndexOrThrow("customer")) ?: "",
            itemName = c.getString(c.getColumnIndexOrThrow("item_name")) ?: "",
            driver = c.getString(c.getColumnIndexOrThrow("driver")) ?: "",
            manager = c.getString(c.getColumnIndexOrThrow("manager")) ?: "",
            tareWeight = c.getDouble(c.getColumnIndexOrThrow("tare_weight")),
            passengers = c.getInt(c.getColumnIndexOrThrow("passengers")),
            direction = c.getString(c.getColumnIndexOrThrow("direction")) ?: "입고",
            memo = c.getString(c.getColumnIndexOrThrow("memo")) ?: "",
            updatedAt = c.getString(c.getColumnIndexOrThrow("updated_at")) ?: ""
        )
    }

    private fun nextTicketLocked(db: SQLiteDatabase, whenDate: Date): Pair<String, Int> {
        val prefix = (getSetting("ticket_prefix") ?: "W").ifEmpty { "W" }
        val day = dayFormat.format(whenDate)
        val head = "$prefix-$day-"
        var maxSeq = 0
        db.rawQuery("SELECT ticket_no FROM weighings WHERE ticket_no LIKE ?", arrayOf("$head%")).use { c ->
            while (c.moveToNext()) {
                val t = c.getString(0) ?: continue
                val idx = t.lastIndexOf('-')
                if (idx >= 0) {
                    val n = t.substring(idx + 1).trim().toIntOrNull()
                    if (n != null && n > maxSeq) maxSeq = n
                }
            }
        }
        val next = maxSeq + 1
        val ticket = head + String.format(Locale.US, "%03d", next)
        return Pair(ticket, next)
    }

    private fun getByIdLocked(db: SQLiteDatabase, id: Long): Weighing? {
        db.rawQuery("SELECT * FROM weighings WHERE id=?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) return cursorToWeighing(c)
        }
        return null
    }

    // ------------------------------------------------------------------
    // 계량 저장
    // ------------------------------------------------------------------
    /** 1차 계량 저장 -> WAITING. */
    @Synchronized
    fun saveFirst(input: WeighInput): Weighing {
        val db = writableDatabase
        val now = Date()
        val ts = dateTimeFormat.format(now)
        val today = dateFormat.format(now)
        val (ticket, seq) = nextTicketLocked(db, now)
        val cv = ContentValues()
        cv.put("ticket_no", ticket)
        cv.put("seq_no", seq)
        cv.put("weigh_date", today)
        cv.put("first_time", ts)
        cv.put("second_time", "")
        cv.put("vehicle_no", input.vehicleNo.trim())
        cv.put("company_affil", input.companyAffil.trim())
        cv.put("item_name", input.itemName.trim())
        cv.put("customer", input.customer.trim())
        cv.put("driver", input.driver.trim())
        cv.put("manager", input.manager.trim())
        cv.put("passengers", input.passengers)
        cv.put("direction", input.direction.trim().ifEmpty { "입고" })
        cv.put("first_weight", input.weight)
        cv.put("second_weight", 0.0)
        cv.put("loss_kg", input.lossKg)
        cv.put("loss_pct", input.lossPct)
        cv.put("net_weight", 0.0)
        cv.put("unit_price", input.unitPrice)
        cv.put("amount", 0L)
        cv.put("memo", input.memo.trim())
        cv.put("single_shot", 0)
        cv.put("status", STATUS_WAITING)
        cv.put("unstable_flag", if (input.unstable) 1 else 0)
        cv.put("unit", input.unit)
        cv.put("created_at", ts)
        val id = db.insertOrThrow("weighings", null, cv)
        return getByIdLocked(db, id) ?: throw IllegalStateException("failed to read saved weighing")
    }

    /** 2차 계량 완료 -> DONE (실중량·금액 계산). */
    @Synchronized
    fun completeSecond(id: Long, input: WeighInput, secondWeight: Double): Weighing {
        val db = writableDatabase
        val row = getByIdLocked(db, id) ?: throw IllegalArgumentException("weighing $id not found")
        if (row.status != STATUS_WAITING) throw IllegalStateException("weighing $id is not WAITING")
        val net = WeighMath.calcNet(row.firstWeight, secondWeight, input.lossPct, input.lossKg)
        val priceUnit = getSetting("price_unit") ?: "kg"
        val amount = WeighMath.calcAmount(net.netWeight, row.unit, priceUnit, input.unitPrice)
        val ts = dateTimeFormat.format(Date())
        val cv = ContentValues()
        cv.put("second_time", ts)
        cv.put("second_weight", secondWeight)
        cv.put("loss_kg", net.lossWeight)
        cv.put("loss_pct", net.lossPct)
        cv.put("net_weight", net.netWeight)
        cv.put("unit_price", input.unitPrice)
        cv.put("amount", amount)
        cv.put("manager", input.manager.trim())
        cv.put("passengers", input.passengers)
        cv.put("direction", input.direction.trim().ifEmpty { "입고" })
        cv.put("memo", input.memo.trim())
        cv.put("unstable_flag", if (input.unstable) 1 else 0)
        cv.put("status", STATUS_DONE)
        cv.put("single_shot", 0)
        db.update("weighings", cv, "id=?", arrayOf(id.toString()))
        return getByIdLocked(db, id) ?: throw IllegalStateException("failed to read updated weighing")
    }

    /** 1회 단발 계량 -> DONE (second_weight=0, single_shot=1). */
    @Synchronized
    fun saveSingle(input: WeighInput): Weighing {
        return insertCompleted(input, input.weight, 0.0, true)
    }

    /** 수동(직접 입력) 계량 -> DONE. secondWeight 가 0이면 단발 처리. */
    @Synchronized
    fun saveManual(input: WeighInput, firstWeight: Double, secondWeight: Double): Weighing {
        val single = secondWeight == 0.0
        return insertCompleted(input, firstWeight, secondWeight, single)
    }

    private fun insertCompleted(
        input: WeighInput,
        firstWeight: Double,
        secondWeight: Double,
        singleShot: Boolean
    ): Weighing {
        val db = writableDatabase
        val now = Date()
        val ts = dateTimeFormat.format(now)
        val today = dateFormat.format(now)
        val (ticket, seq) = nextTicketLocked(db, now)
        val net = WeighMath.calcNet(firstWeight, secondWeight, input.lossPct, input.lossKg)
        val priceUnit = getSetting("price_unit") ?: "kg"
        val amount = WeighMath.calcAmount(net.netWeight, input.unit, priceUnit, input.unitPrice)
        val cv = ContentValues()
        cv.put("ticket_no", ticket)
        cv.put("seq_no", seq)
        cv.put("weigh_date", today)
        cv.put("first_time", ts)
        cv.put("second_time", ts)
        cv.put("vehicle_no", input.vehicleNo.trim())
        cv.put("company_affil", input.companyAffil.trim())
        cv.put("item_name", input.itemName.trim())
        cv.put("customer", input.customer.trim())
        cv.put("driver", input.driver.trim())
        cv.put("manager", input.manager.trim())
        cv.put("passengers", input.passengers)
        cv.put("direction", input.direction.trim().ifEmpty { "입고" })
        cv.put("first_weight", firstWeight)
        cv.put("second_weight", secondWeight)
        cv.put("loss_kg", net.lossWeight)
        cv.put("loss_pct", net.lossPct)
        cv.put("net_weight", net.netWeight)
        cv.put("unit_price", input.unitPrice)
        cv.put("amount", amount)
        cv.put("memo", input.memo.trim())
        cv.put("single_shot", if (singleShot) 1 else 0)
        cv.put("status", STATUS_DONE)
        cv.put("unstable_flag", if (input.unstable) 1 else 0)
        cv.put("unit", input.unit)
        cv.put("created_at", ts)
        val id = db.insertOrThrow("weighings", null, cv)
        return getByIdLocked(db, id) ?: throw IllegalStateException("failed to read saved weighing")
    }

    /** DONE 기록을 1차 계량 대기(WAITING)로 되돌린다 (2차->1차). */
    @Synchronized
    fun reopenToWaiting(id: Long): Weighing? {
        val db = writableDatabase
        val row = getByIdLocked(db, id) ?: return null
        if (row.status != STATUS_DONE) return row
        val cv = ContentValues()
        cv.put("status", STATUS_WAITING)
        cv.put("second_time", "")
        cv.put("second_weight", 0.0)
        cv.put("net_weight", 0.0)
        cv.put("loss_kg", 0.0)
        cv.put("loss_pct", 0.0)
        cv.put("amount", 0L)
        cv.put("single_shot", 0)
        db.update("weighings", cv, "id=?", arrayOf(id.toString()))
        return getByIdLocked(db, id)
    }

    @Synchronized
    fun deleteRecord(id: Long): Boolean {
        return writableDatabase.delete("weighings", "id=?", arrayOf(id.toString())) > 0
    }

    // ------------------------------------------------------------------
    // 조회
    // ------------------------------------------------------------------
    @Synchronized
    fun getWaiting(): List<Weighing> {
        val out = ArrayList<Weighing>()
        readableDatabase.rawQuery(
            "SELECT * FROM weighings WHERE status=? ORDER BY first_time DESC, id DESC",
            arrayOf(STATUS_WAITING)
        ).use { c ->
            while (c.moveToNext()) out.add(cursorToWeighing(c))
        }
        return out
    }

    @Synchronized
    fun findWaitingByVehicle(vehicleNo: String): Weighing? {
        val plate = vehicleNo.trim()
        if (plate.isEmpty()) return null
        readableDatabase.rawQuery(
            "SELECT * FROM weighings WHERE status=? AND vehicle_no=? ORDER BY first_time DESC, id DESC LIMIT 1",
            arrayOf(STATUS_WAITING, plate)
        ).use { c ->
            if (c.moveToNext()) return cursorToWeighing(c)
        }
        return null
    }

    @Synchronized
    fun getRecord(id: Long): Weighing? = getByIdLocked(readableDatabase, id)

    @Synchronized
    fun searchDone(keyword: String): List<Weighing> {
        val out = ArrayList<Weighing>()
        val db = readableDatabase
        val kw = keyword.trim()
        val cursor: Cursor = if (kw.isEmpty()) {
            db.rawQuery(
                "SELECT * FROM weighings WHERE status=? " +
                    "ORDER BY COALESCE(NULLIF(second_time,''), first_time) DESC, id DESC LIMIT 500",
                arrayOf(STATUS_DONE)
            )
        } else {
            val like = "%" + kw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
            db.rawQuery(
                "SELECT * FROM weighings WHERE status=? AND (" +
                    "vehicle_no LIKE ? ESCAPE '\\' OR customer LIKE ? ESCAPE '\\' OR item_name LIKE ? ESCAPE '\\') " +
                    "ORDER BY COALESCE(NULLIF(second_time,''), first_time) DESC, id DESC LIMIT 500",
                arrayOf(STATUS_DONE, like, like, like)
            )
        }
        cursor.use { c ->
            while (c.moveToNext()) out.add(cursorToWeighing(c))
        }
        return out
    }

    @Synchronized
    fun countWaiting(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM weighings WHERE status=?", arrayOf(STATUS_WAITING)).use { c ->
            if (c.moveToFirst()) return c.getInt(0)
        }
        return 0
    }

    /** 차량 번호 칸 목록: 차량등록(vehicles) 먼저(차량번호 순) + 과거 weighings(자주/최근 순, 중복 제거). */
    @Synchronized
    fun savedVehicleNumbers(): List<String> {
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        val db = readableDatabase
        db.rawQuery("SELECT plate FROM vehicles ORDER BY plate ASC", null).use { c ->
            while (c.moveToNext()) {
                val plate = (c.getString(0) ?: "").trim()
                if (plate.isNotEmpty() && seen.add(plate)) out.add(plate)
            }
        }
        db.rawQuery(
            "SELECT TRIM(vehicle_no) AS v, COUNT(*) AS c, " +
                "MAX(COALESCE(NULLIF(second_time,''), NULLIF(first_time,''), created_at)) AS t " +
                "FROM weighings WHERE TRIM(vehicle_no) <> '' " +
                "GROUP BY TRIM(vehicle_no) ORDER BY c DESC, t DESC, v ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val plate = (c.getString(0) ?: "").trim()
                if (plate.isNotEmpty() && seen.add(plate)) out.add(plate)
            }
        }
        return out
    }

    @Synchronized
    fun latestWeighingByVehicle(plate: String): Weighing? {
        val p = plate.trim()
        if (p.isEmpty()) return null
        readableDatabase.rawQuery(
            "SELECT * FROM weighings WHERE TRIM(vehicle_no)=? " +
                "ORDER BY COALESCE(NULLIF(second_time,''), NULLIF(first_time,''), created_at) DESC, id DESC LIMIT 1",
            arrayOf(p)
        ).use { c ->
            if (c.moveToNext()) return cursorToWeighing(c)
        }
        return null
    }

    // ------------------------------------------------------------------
    // 차량등록 (vehicles)
    // ------------------------------------------------------------------
    @Synchronized
    fun listVehicles(keyword: String = ""): List<Vehicle> {
        val out = ArrayList<Vehicle>()
        val db = readableDatabase
        val kw = keyword.trim()
        val cursor = if (kw.isEmpty()) {
            db.rawQuery("SELECT * FROM vehicles ORDER BY plate ASC", null)
        } else {
            val like = "%" + kw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
            db.rawQuery(
                "SELECT * FROM vehicles WHERE plate LIKE ? ESCAPE '\\' OR company_affil LIKE ? ESCAPE '\\' " +
                    "OR customer LIKE ? ESCAPE '\\' OR item_name LIKE ? ESCAPE '\\' OR driver LIKE ? ESCAPE '\\' " +
                    "ORDER BY plate ASC",
                arrayOf(like, like, like, like, like)
            )
        }
        cursor.use { c ->
            while (c.moveToNext()) out.add(cursorToVehicle(c))
        }
        return out
    }

    @Synchronized
    fun getVehicle(plate: String): Vehicle? {
        readableDatabase.rawQuery("SELECT * FROM vehicles WHERE plate=?", arrayOf(plate.trim())).use { c ->
            if (c.moveToNext()) return cursorToVehicle(c)
        }
        return null
    }

    /** 차량등록 정보, 없으면 같은 차량번호의 가장 최근 계량 기록. */
    @Synchronized
    fun getVehicleOrLatest(plate: String): Vehicle? {
        val p = plate.trim()
        if (p.isEmpty()) return null
        getVehicle(p)?.let { return it }
        val row = latestWeighingByVehicle(p) ?: return null
        return Vehicle(
            plate = row.vehicleNo.trim(),
            companyAffil = row.companyAffil,
            customer = row.customer,
            itemName = row.itemName,
            driver = row.driver,
            manager = row.manager,
            tareWeight = row.firstWeight,
            passengers = row.passengers,
            direction = row.direction,
            memo = row.memo,
            updatedAt = row.firstTime
        )
    }

    @Synchronized
    fun saveVehicle(v: Vehicle): Vehicle {
        val plate = v.plate.trim()
        if (plate.isEmpty()) throw IllegalArgumentException("차량번호가 비어 있습니다")
        val ts = dateTimeFormat.format(Date())
        val cv = ContentValues()
        cv.put("plate", plate)
        cv.put("company_affil", v.companyAffil.trim())
        cv.put("customer", v.customer.trim())
        cv.put("item_name", v.itemName.trim())
        cv.put("driver", v.driver.trim())
        cv.put("manager", v.manager.trim())
        cv.put("tare_weight", v.tareWeight)
        cv.put("passengers", v.passengers)
        cv.put("direction", v.direction.trim().ifEmpty { "입고" })
        cv.put("memo", v.memo.trim())
        cv.put("updated_at", ts)
        writableDatabase.insertWithOnConflict("vehicles", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        return getVehicle(plate) ?: v
    }

    @Synchronized
    fun deleteVehicle(plate: String): Boolean {
        return writableDatabase.delete("vehicles", "plate=?", arrayOf(plate.trim())) > 0
    }

    companion object {
        const val DB_NAME = "weighbridge.db"
        const val DB_VERSION = 1
        const val STATUS_WAITING = "WAITING"
        const val STATUS_DONE = "DONE"

        // v1.0.4: F31=4 명령 모드 중량 자동 요청(D{dd}KW) 설정 키
        const val SETTING_COMMAND_MODE_POLL = "command_mode_poll"
        const val SETTING_POLL_INTERVAL_MS = "poll_interval_ms"

        // v1.0.5: CI-600 접점 설정(S1/S2) 마지막 입력값 — 앱을 꺼도 남는다
        const val SETTING_SP1_VALUE = "sp1_value"
        const val SETTING_SP2_VALUE = "sp2_value"

        // v1.0.8: 그래프 기록 주기 — REALTIME / ONE_MIN / TEN_MIN
        const val SETTING_GRAPH_INTERVAL = "graph_interval_mode"
        const val DEFAULT_GRAPH_INTERVAL = "REALTIME"
        const val DEFAULT_POLL_INTERVAL_MS = 300L
        const val MIN_POLL_INTERVAL_MS = 150L
        const val MAX_POLL_INTERVAL_MS = 2000L

        /** poll_interval_ms 설정값을 150~2000ms 로 제한한다. 비었거나 숫자가 아니면 기본 300ms. */
        fun clampPollIntervalMs(raw: String?): Long {
            val n = raw?.trim()?.toLongOrNull() ?: DEFAULT_POLL_INTERVAL_MS
            return n.coerceIn(MIN_POLL_INTERVAL_MS, MAX_POLL_INTERVAL_MS)
        }

        val DEFAULT_SETTINGS: Map<String, String> = linkedMapOf(
            "sim_mode" to "1",
            // TCP 연결 방식: SERVER(폰이 수신 대기 — NetEye가 Client 모드일 때) / CLIENT(폰이 직접 접속)
            "tcp_mode" to "SERVER",
            "tcp_listen_port" to "4001",
            // NetEye S4101WD 의 WAN IP / Client Mode Target(Server) 포트
            "tcp_host" to "10.11.105.123",
            "tcp_port" to "5051",
            "allow_unstable" to "1",
            // CI-200 F26 Device ID (00~99) — 원격 영점 명령 'D{dd}KZ' · 중량 요청 'D{dd}KW' 에 사용
            "device_id" to "00",
            // F31=4 명령 모드: 켜면 poll_interval_ms 마다 'D{dd}KW' 를 보내 실시간 중량을 받는다 (기본 ON)
            "command_mode_poll" to "1",
            // 중량 요청 주기 (ms, 150~2000 으로 제한)
            "poll_interval_ms" to "300",
            // CI-600 1·2차 접점 설정(S1/S2) 마지막 입력값 (예: "1500" / "3000", 빈 값이면 미입력)
            SETTING_SP1_VALUE to "",
            SETTING_SP2_VALUE to "",
            // 그래프 기록 주기: 실시간(기본) / 1분 / 10분 — 그래프 표본 기록에만 적용, LED 중량은 항상 실시간
            SETTING_GRAPH_INTERVAL to DEFAULT_GRAPH_INTERVAL,
            // ---- v2.1.0 저울 2대 동시 모니터 ----
            // 저울 1 은 위의 기존 키(tcp_mode/tcp_host/tcp_port/tcp_listen_port/device_id/decimal_places/
            // command_mode_poll/poll_interval_ms/sp1_value/sp2_value/sim_mode)를 그대로 쓰고,
            // 이름·사용 여부와 감지 자리수만 새 키를 쓴다.
            "s1_enabled" to "1",
            "s1_label" to "저울 1",
            // 저울 2 는 s2_* 키로 완전히 분리한다 (기본: 사용 ON, 서버 대기 4002, 클라이언트 포트 45052, 시뮬레이터 OFF)
            "s2_enabled" to "1",
            "s2_label" to "저울 2",
            "s2_conn_mode" to "SERVER",
            "s2_tcp_host" to "",
            "s2_tcp_port" to "45052",
            "s2_server_port" to "4002",
            "s2_device_id" to "00",
            "s2_decimal_places" to "AUTO",
            "s2_command_mode_poll" to "1",
            "s2_poll_interval_ms" to "300",
            "s2_sp1_value" to "",
            "s2_sp2_value" to "",
            "s2_sim_mode" to "0",
            "s2_detected_decimals" to "0",
            // 소수점 자리수: AUTO(연결된 CI-200 표시를 그대로 따라감) / 0 / 1 / 2 / 3
            "decimal_places" to "AUTO",
            // 마지막으로 수신한 CI-200 프레임의 무게 필드에서 감지한 소수 자리수 (AUTO 의 기준값)
            "detected_decimals" to "0",
            "vehicle_popup_enabled" to "1",
            "show_price" to "0",
            "auto_print" to "1",
            "company_name" to "전자저울 전북총판",
            "company_phone" to "063-717-5033",
            "company_fax" to "",
            "company_addr" to "전북특별자치도 전주시 덕진구 만성북로 51-25, 스페이스온 지식산업센터 1층 1057호",
            "ticket_prefix" to "W",
            "unit" to "kg",
            "price_unit" to "kg",
            // ---- v3.0.0 상용 납품 에디션 ----
            // 상호 · 연락처 커스텀 브랜딩 (강병열 팀장 기준 기본값, 설정에서 거래처별로 바꾼다)
            BrandingSettings.KEY_APP_TITLE to BrandingSettings.DEFAULT_APP_TITLE,
            BrandingSettings.KEY_COMPANY to BrandingSettings.DEFAULT_COMPANY,
            BrandingSettings.KEY_PHONE to BrandingSettings.DEFAULT_PHONE,
            BrandingSettings.KEY_TICKET_TITLE to BrandingSettings.DEFAULT_TICKET_TITLE,
            // SP1/SP2 도달 · 과부하 · 연결 끊김 알림 — 화면 배너는 기본 켜짐, 소리는 기본 꺼짐(진동만)
            "alarm_enabled" to "1",
            "alarm_vibrate" to "1",
            "alarm_sound" to "0",
            "alarm_conn_loss" to "1",
            // 화면 켜짐 유지 — 기본 켜짐
            "keep_screen_on" to "1",
            // 관리자 PIN 잠금 — 기본 꺼짐(덮어 설치한 사용자가 잠기지 않도록)
            "admin_pin_enabled" to "0",
            "admin_pin_code" to ""
        )
    }
}
