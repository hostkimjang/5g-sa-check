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
class Journal private constructor(context: Context) : SQLiteOpenHelper(context, "radio.db", null, 7) {
    private val aliases = context.getSharedPreferences("cell_aliases", Context.MODE_PRIVATE)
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
        NrStore.create(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE spans ADD COLUMN band TEXT")
        if (oldVersion < 3) ObservationStore.create(db)
        if (oldVersion < 4 && newVersion >= 4) SurveyStore.create(db)
        if (oldVersion < 5 && newVersion >= 5) StationStore.create(db)
        if (newVersion >= 6 && oldVersion < 6) {
            // New tables created above already have this column. Null means no contemporaneous result.
            if (oldVersion >= 3) db.execSQL("ALTER TABLE observations ADD COLUMN tower TEXT")
            if (oldVersion >= 4) db.execSQL("ALTER TABLE survey ADD COLUMN tower TEXT")
            if (oldVersion >= 5) StationStore.indexCells(db)
        }
        if (oldVersion < 7 && newVersion >= 7) NrStore.create(db)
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
                    if (visit != null || sample != null) {
                        recordLocations(db, requireNotNull(r), requireNotNull(recording), mono, visit, sample, survey.started)
                    }
                    if (wall - lastPurge >= 6 * 60 * MINUTE) {
                        val cutoff = arrayOf(dayStart(wall, 30).toString())
                        db.delete("spans", "end <= ?", cutoff)
                        db.delete("events", "at < ?", cutoff)
                        deleteCellHistory(db, cutoff)
                        lastPurge = wall
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                unavailable = false
            } catch (_: android.database.SQLException) { unavailable = true }
        }
    }

    /** Capture evidence without opening the map or sending a lookup. The current sample
     * participates in its own fit. The ordered queue cannot see later observations. */
    internal fun recordLocations(db: SQLiteDatabase, reading: Reading, level: Recording, mono: Long,
                                 visit: Observation?, sample: Pair<SurveyKey, SurveySample>?, started: Long = 0) {
        val b = reading.band
        val signal = Signal(reading.mode, b.key, b.alias, b.channel)
        val key = SurveyKey.from(reading.line, signal)
        val point = sample?.takeIf { it.first == key && level == Recording.SURVEY }?.second
        fun capture(event: Observation, measurement: SurveySample? = null): TowerSnapshot? {
            val q = snapshotQuery(event, reading, level, mono, measurement, started) ?: return null
            val phone = q.phone ?: return null
            if (level == Recording.SURVEY && key?.rat == Rat.NR && q.reference != null) {
                val codes = aliases.getString("seed", null)?.let {
                    runCatching { CellAliases(android.util.Base64.decode(it, android.util.Base64.NO_WRAP)) }.getOrNull()
                }
                if (codes != null) NrStore.remember(db, key, event.at, q.reference, codes)
            }
            val since = dayStart(event.at, 30)
            val custom = StationStore.forCell(db, event, since, event.at)?.let {
                checkedPin(it, phone, q.distance).pin
            }
            val match = runCatching { towers.find(q) }.getOrDefault(Lookup())
            val needFit = custom == null && match.pin?.let { it.source == PinSource.DATABASE && it.areaMatched } != true
            val evidence = if (level == Recording.SURVEY && needFit && key != null) {
                if (key.rat == Rat.NR) {
                    val past = NrStore.read(db, key, since, event.at)
                    val now = if (q.dbm != null || q.nrIndex != null)
                        SurveySample(phone, event.at, q.dbm, null, q.nrIndex, q.quality) else null
                    analyzeNrHistory(key, phone, past.copy(samples = listOfNotNull(now) + past.samples))
                } else {
                    val past = SurveyStore.read(db, key, since, event.at, snapshots = false)
                    val all = if (point != null && point.wall <= event.at) listOf(point) + past else past
                    analyzeSurvey(key, phone, all)
                }
            } else null
            // A four-to-seven point preview is for the interactive map only.
            val archived = evidence?.candidate?.takeUnless { it.provisional && it.used < MIN_POWER_POINTS }
            val result = resolveTower(q, match, custom, archived)
            return TowerSnapshot(result.pin, q.dbm, q.distance?.ta, q.nrIndex, q.quality, evidence?.samples?.size ?: 0)
        }
        val movement = if (point == null) null else {
            val anchor = Observation(reading.line, point.wall, signal, null, point.point)
            point.copy(snapshot = capture(anchor, point))
        }
        if (visit != null) {
            val saved = if (movement != null && movement.wall == visit.at && movement.point == visit.point &&
                visit.signal == signal) movement.snapshot else capture(visit)
            ObservationStore.insert(db, visit.copy(snapshot = saved))
        }
        if (movement != null && key != null) SurveyStore.insert(db, key, movement)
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
            val now = System.currentTimeMillis()
            val history = try {
                measurements(key, dayStart(now, 30), minOf(now, end))
            } catch (_: android.database.SQLException) { null }
            towerWorker.execute {
                val result = history?.let { it.analyze(key, visit.point) }
                main.post { done(result) }
            }
        }
    }

    private fun measurements(key: SurveyKey, since: Long, until: Long) =
        if (key.rat == Rat.NR) NrStore.read(readableDatabase, key, since, until)
        else SurveyHistory(SurveyStore.read(readableDatabase, key, since, until))

    private fun SurveyHistory.analyze(key: SurveyKey, phone: Position) =
        if (key.rat == Rat.NR) analyzeNrHistory(key, phone, this) else analyzeSurvey(key, phone, samples)

    internal fun towerAt(query: TowerQuery, area: Candidate?, cumulative: Boolean = false, done: (TowerResult) -> Unit) {
        io.execute {
            val now = System.currentTimeMillis()
            val since = dayStart(now, 30)
            val recent = cumulative && !query.current && query.signal.mode == Mode.SA
            val custom = runCatching { StationStore.forCell(readableDatabase, query.visit, since) }.getOrNull()
            // Newer measurements are opt-in on historical views. Never rewrite a frozen snapshot.
            val key = SurveyKey.from(query.line, query.signal)
            val history = if (query.current) null else runCatching {
                key?.let { measurements(it, since, if (recent) now else minOf(now, query.visit.at)) }
            }.getOrNull()
            // Historical comparisons can cost more than live ID lookups. Don't stall telephony writes.
            towerWorker.execute {
                val match = runCatching { towers.find(query) }.getOrElse {
                    Lookup(reason = "내장 셀 자료를 읽을 수 없어요.")
                }
                val phone = query.phone
                val fit = if (history != null && key != null && phone != null) history.analyze(key, phone) else null
                val candidate = if (query.current) area else fit?.candidate
                val visible = fit?.takeIf { key?.rat == Rat.NR }
                val result = resolveTower(query, match, custom, candidate).copy(cumulative = recent,
                    observations = visible?.samples.orEmpty(), survey = visible)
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
            val ok = runCatching { deleteImportedSites(writableDatabase) }.isSuccess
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
                    deleteCellHistory(db)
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
        internal fun deleteCellHistory(db: SQLiteDatabase, cutoff: Array<String>? = null) {
            for (table in listOf("observations", "survey", "nr_family")) {
                db.delete(table, cutoff?.let { "at < ?" }, cutoff)
            }
            db.delete("stations", cutoff?.let { "added < ?" }, cutoff)
        }

        internal fun deleteImportedSites(db: SQLiteDatabase) {
            db.beginTransaction()
            try {
                db.delete("stations", null, null)
                // Erase the imported coordinates, retaining the phone's own timing and signal.
                for (table in listOf("observations", "survey")) {
                    db.compileStatement("UPDATE $table SET tower=? WHERE rowid=?").use { update ->
                        var last = 0L
                        do {
                            val rows = db.rawQuery("SELECT rowid,tower FROM $table WHERE rowid>? AND " +
                                "tower LIKE 'UPLOAD|%' ORDER BY rowid LIMIT 256", arrayOf(last.toString())).use { c ->
                                buildList { while (c.moveToNext()) add(c.getLong(0) to c.getString(1)) }
                            }
                            for ((id, value) in rows) {
                                val clean = TowerSnapshot.decode(value)?.copy(pin = null)?.encode()
                                if (clean == null) update.bindNull(1) else update.bindString(1, clean)
                                update.bindLong(2, id)
                                update.executeUpdateDelete()
                                last = id
                            }
                        } while (rows.size == 256)
                    }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }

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
