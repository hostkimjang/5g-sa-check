package kr.sacheck.android

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase

data class MapPage(val offset: Int, val total: Int, val points: List<Observation>)

/** Separate from mode history so the user can erase all cell and location data independently. */
object ObservationStore {
    const val PAGE = 200
    fun create(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE observations (
            sub INTEGER NOT NULL, label TEXT NOT NULL, at INTEGER NOT NULL,
            mode TEXT NOT NULL, band TEXT, cell TEXT, channel INTEGER,
            oldmode TEXT, oldband TEXT, oldcell TEXT, oldchannel INTEGER,
            lat REAL, lon REAL, accuracy INTEGER, age INTEGER, tower TEXT)""")
        db.execSQL("CREATE INDEX observation_time ON observations(at)")
    }

    fun insert(db: SQLiteDatabase, visit: Observation) {
        val now = visit.signal
        val old = visit.before
        val p = visit.point?.takeIf { it.valid }
        db.execSQL("INSERT INTO observations VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", arrayOf<Any?>(
            visit.line.id, visit.line.label, visit.at, now.mode.name, now.band, now.cell, now.channel,
            old?.mode?.name, old?.band, old?.cell, old?.channel, p?.lat, p?.lon, p?.accuracy, p?.age,
            visit.snapshot?.takeIf { p != null && now.cell != null }?.encode()
        ))
    }

    private fun Cursor.signal(i: Int) = Signal(Mode.valueOf(getString(i)), getString(i+1), getString(i+2),
        if (isNull(i+3)) null else getInt(i+3))

    // Select the correct batch even if the chosen band event is hundreds of observations old.
    fun page(db: SQLiteDatabase, start: Long, end: Long, filter: Int?, offset: Int, focus: Long): MapPage {
        val sql = "SELECT COUNT(*), SUM(CASE WHEN at > ? THEN 1 ELSE 0 END) FROM observations " +
            "WHERE lat IS NOT NULL AND at BETWEEN ? AND ?" + if (filter == null) "" else " AND sub = ?"
        val args = listOfNotNull(focus, start, end, filter).map { it.toString() }.toTypedArray()
        val (count, newer) = db.rawQuery(sql, args).use { c ->
            c.moveToFirst()
            c.getInt(0) to c.getInt(1)
        }
        val target = if (focus > 0) newer else offset
        val first = target.coerceIn(0, (count-1).coerceAtLeast(0)) / PAGE * PAGE
        val result = mutableListOf<Observation>()
        read(db, start, end, filter, first) { result.add(it) }
        return MapPage(first, count, result)
    }

    fun read(db: SQLiteDatabase, start: Long, end: Long, filter: Int?, offset: Int? = null,
             accept: (Observation) -> Unit) {
        val sql = buildString {
            append("SELECT * FROM observations WHERE at BETWEEN ? AND ?")
            if (filter != null) append(" AND sub = ?")
            if (offset != null) append(" AND lat IS NOT NULL")
            append(" ORDER BY at DESC, rowid DESC")
            if (offset != null) append(" LIMIT $PAGE OFFSET ${offset.coerceAtLeast(0)}")
        }
        val args = listOfNotNull(start, end, filter).map { it.toString() }.toTypedArray()
        db.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                val pos = if (c.isNull(11)) null else Position(c.getDouble(11), c.getDouble(12),
                    c.getInt(13), c.getInt(14)).takeIf { it.valid }
                accept(Observation(Line(c.getInt(0), c.getString(1)), c.getLong(2), c.signal(3),
                    if (c.isNull(7)) null else c.signal(7), pos, TowerSnapshot.decode(c.getString(15))))
            }
        }
    }
}
