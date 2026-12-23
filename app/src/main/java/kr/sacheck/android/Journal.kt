package kr.sacheck.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.time.ZoneId
import java.util.concurrent.Executors
import kotlin.math.abs

/** All writes, live interval accounting and queries share one ordered background queue. */
class Journal private constructor(context: Context) : SQLiteOpenHelper(context, "radio.db", null, 5) {
    private val cacheFolder = MapTiles.directory(context)
    private val towers = TowerDirectory(context.applicationContext)
    private val towerWorker = Executors.newSingleThreadExecutor()
    private val parks by lazy {
        context.assets.open(PARK_FILE).bufferedReader().useLines { lines -> lines.map(Station::park).toList() }
    }
    private val bandChanges = BandTransitions()
    private val observations = ObservationTracker()
    private val survey = SurveyRecorder()
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var open: Reading? = null
    private var startMono = 0L
    private var startWall = 0L
    private var lastPurge = 0L
    @Volatile var unavailable = false
        private set

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE spans (sub INTEGER, label TEXT, mode TEXT, start INTEGER, end INTEGER, band TEXT)")
        db.execSQL("CREATE INDEX spans_end ON spans(end)")
        db.execSQL("CREATE TABLE events (sub INTEGER, label TEXT, at INTEGER, type TEXT, mode TEXT, duration INTEGER, note TEXT)")
        db.execSQL("CREATE INDEX event_time ON events(at)")
        ObservationStore.create(db)
        SurveyStore.create(db)
        StationStore.create(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE spans ADD COLUMN band TEXT")
        if (oldVersion < 3) ObservationStore.create(db)
        if (oldVersion < 4 && newVersion >= 4) SurveyStore.create(db)
        if (oldVersion < 5 && newVersion >= 5) StationStore.create(db)
    }

    private fun segment(wall: Long, mono: Long): Segment? {
        val r = open ?: return null
        val duration = (mono - startMono).coerceAtLeast(0)
        // A wall clock correction must never fabricate a long connection.
        val end = if (abs(wall - startWall - duration) > 5000) wall else startWall + duration
        return Segment(r.line, r.mode, end - duration, end, r.band.key)
    }

    fun track(r: Reading?, events: List<Event> = emptyList(), eventLine: Line? = r?.line,
              recording: Recording? = null, position: Position? = null) {
        val wall = System.currentTimeMillis()
        val mono = SystemClock.elapsedRealtime()
        io.execute {
            val prev = open
            val bandEvent = bandChanges.observe(r, mono)
            if (r == null) { observations.clear(); survey.clear() }
            val visit = recording?.let { observations.observe(r, it, position, wall, mono) }
            val sample = recording?.let { survey.observe(r, it, position, wall, mono) }
            val changed = prev?.line != r?.line || prev?.mode != r?.mode || prev?.band?.key != r?.band?.key
            val flush = changed || mono - startMono >= 5 * MINUTE
            val span = if (flush) segment(wall, mono) else null
            if (flush) {
                // Keep adjacent spans contiguous despite rounding between the two clocks.
                startWall = span?.end ?: wall
                startMono = mono
                open = r
            }
            if (span == null && events.isEmpty() && bandEvent == null && visit == null && sample == null &&
                wall - lastPurge < 6 * 60 * MINUTE) return@execute
            try {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    if (span != null && span.end > span.start) {
                        db.execSQL("INSERT INTO spans VALUES(?,?,?,?,?,?)", arrayOf<Any?>(
                            span.line.id, span.line.label, span.mode.name, span.start, span.end, span.band
                        ))
                    }
                    fun insert(line: Line, evt: Event) {
                        db.execSQL("INSERT INTO events VALUES(?,?,?,?,?,?,?)", arrayOf<Any>(
                            line.id, line.label, wall, evt.type.name, evt.mode.name, evt.duration, evt.note
                        ))
                    }
                    if (eventLine != null) events.forEach { insert(eventLine, it) }
                    if (r != null && bandEvent != null) insert(r.line, bandEvent)
                    if (visit != null) ObservationStore.insert(db, visit)
                    if (sample != null) SurveyStore.insert(db, sample.first, sample.second)
                    if (wall - lastPurge >= 6 * 60 * MINUTE) {
                        val cutoff = arrayOf(dayStart(wall, 30).toString())
                        db.delete("spans", "end <= ?", cutoff)
                        db.delete("events", "at < ?", cutoff)
                        db.delete("observations", "at < ?", cutoff)
                        db.delete("survey", "at < ?", cutoff)
                        db.delete("stations", "added < ?", cutoff)
                        lastPurge = wall
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                unavailable = false
            } catch (_: android.database.SQLException) { unavailable = true }
        }
    }

    fun query(days: Int, filter: Int?, details: Boolean = false, day: Long? = null, done: (Stats?) -> Unit) {
        val wall = System.currentTimeMillis()
        val mono = SystemClock.elapsedRealtime()
        io.execute {
            val zone = ZoneId.systemDefault()
            val from = dayStart(wall, days, zone)
            val trace = if (details) Timeline(from, wall, day, zone) else null
            val stats = Stats(from, wall, filter, zone, trace)
            try {
                val db = readableDatabase
                val range = arrayOf(stats.from.toString(), wall.toString())
                segment(wall, mono)?.let(stats::add)
                db.rawQuery("SELECT * FROM spans WHERE end > ? AND start <= ? ORDER BY end DESC", range).use { c ->
                    while (c.moveToNext()) {
                        stats.add(Segment(Line(c.getInt(0), c.getString(1)), Mode.valueOf(c.getString(2)),
                            c.getLong(3), c.getLong(4), c.getString(5)))
                    }
                }
                db.rawQuery(EVENTS_IN_RANGE, range).use { c ->
                    while (c.moveToNext()) {
                        val event = Event(EventType.valueOf(c.getString(3)), Mode.valueOf(c.getString(4)),
                            c.getLong(5), c.getString(6))
                        stats.add(Record(Line(c.getInt(0), c.getString(1)), c.getLong(2),
                            if (c.getInt(7) == 1) event.afterRecordedFlight() else event, c.getInt(8) == 1))
                    }
                }
                if (trace != null) ObservationStore.read(db, trace.start, trace.end, filter, accept = trace::add)
                main.post { done(stats) }
            } catch (_: android.database.SQLException) { main.post { done(null) } }
        }
    }

    fun places(start: Long, end: Long, filter: Int?, offset: Int, focus: Long, done: (MapPage?) -> Unit) {
        io.execute {
            try {
                val result = ObservationStore.page(readableDatabase, start, end, filter, offset, focus)
                main.post { done(result) }
            } catch (_: android.database.SQLException) { main.post { done(null) } }
        }
    }

    internal fun surveyAt(visit: Observation, end: Long, done: (SurveyResult?) -> Unit) {
        val key = SurveyKey.from(visit.line, visit.signal)
        if (key == null || visit.point == null) { done(null); return }
        io.execute {
            val result = try {
                val data = SurveyStore.read(readableDatabase, key, dayStart(System.currentTimeMillis(), 30), end)
                analyzeSurvey(key, visit.point, data)
            } catch (_: android.database.SQLException) { null }
            main.post { done(result) }
        }
    }

    internal fun towerAt(query: TowerQuery, area: Candidate?, done: (TowerResult) -> Unit) {
        io.execute {
            val since = dayStart(System.currentTimeMillis(), 30)
            val custom = runCatching { StationStore.forCell(readableDatabase, query.visit, since) }.getOrNull()
            // Historical comparisons can cost more than live ID lookups. Don't stall telephony writes.
            towerWorker.execute {
                val match = runCatching { towers.find(query) }.getOrElse {
                    Lookup(reason = "내장 셀 자료를 읽을 수 없어요.")
                }
                val result = resolveTower(query, match, custom, area)
                main.post { done(result) }
            }
        }
    }

    internal fun stations(visit: Observation, area: Candidate?, done: (StationLayer?) -> Unit) {
        io.execute {
            val result = runCatching {
                StationStore.layer(readableDatabase, visit, area, dayStart(System.currentTimeMillis(), 30), parks)
            }.getOrNull()
            main.post { done(result) }
        }
    }

    internal fun addStations(stations: List<Station>, done: (Int?) -> Unit) {
        io.execute {
            val count = runCatching { StationStore.add(writableDatabase, stations, System.currentTimeMillis()) }.getOrNull()
            main.post { done(count) }
        }
    }

    internal fun deleteStations(done: (Boolean) -> Unit) {
        io.execute {
            val ok = runCatching { writableDatabase.delete("stations", null, null) }.isSuccess
            main.post { done(ok) }
        }
    }

    fun clear(onlyCells: Boolean = false, done: (Boolean) -> Unit) {
        val wall = System.currentTimeMillis()
        val mono = SystemClock.elapsedRealtime()
        io.execute {
            try {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    db.delete("observations", null, null)
                    db.delete("survey", null, null)
                    db.delete("stations", null, null)
                    if (!onlyCells) {
                        db.delete("events", null, null)
                        db.delete("spans", null, null)
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                observations.clear()
                survey.clear()
                if (!onlyCells) {
                    startMono = mono
                    startWall = wall
                    bandChanges.clear()
                }
                val cleared = MapTiles.clearCache(cacheFolder)
                towerWorker.execute { towers.clear() }
                unavailable = false
                main.post { done(cleared) }
            } catch (_: android.database.SQLException) { main.post { done(false) } }
        }
    }

    companion object {
        // Pre-fix result rows did not include a manual/automatic marker in note. Correct only
        // when this SIM has a recorded airplane event inside that exact observation interval.
        // Read across midnight without rewriting the old history or inventing an exit time.
        internal const val EVENTS_IN_RANGE = """
            SELECT e.*, CASE WHEN e.note = '' AND e.type IN ('RECOVERED','STILL_LOW','UNVERIFIED')
                AND e.duration BETWEEN 0 AND 100000 THEN EXISTS (
                    SELECT 1 FROM events f WHERE f.at BETWEEN e.at - e.duration AND e.at
                    AND f.sub = e.sub AND f.type = 'MODE' AND f.mode = 'AIRPLANE'
            ) ELSE 0 END,
            CASE WHEN e.type = 'BAND_CHANGE' THEN EXISTS (
                SELECT 1 FROM observations o WHERE o.at = e.at AND o.sub = e.sub AND o.lat IS NOT NULL
            ) ELSE 0 END
            FROM events e WHERE e.at BETWEEN ? AND ? ORDER BY e.at DESC, e.rowid DESC
        """
        private var shared: Journal? = null
        @Synchronized fun get(context: Context): Journal = shared ?: Journal(context.applicationContext)
            .also { shared = it }
    }
}
