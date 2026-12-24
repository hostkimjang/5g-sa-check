package kr.sacheck.android

import android.database.sqlite.SQLiteDatabase

internal const val MAX_STATIONS = 20_000
internal object StationStore {
    fun create(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE stations (
            lat INTEGER NOT NULL, lon INTEGER NOT NULL, mask INTEGER NOT NULL,
            name TEXT NOT NULL, source TEXT NOT NULL, operator TEXT NOT NULL,
            hz INTEGER NOT NULL, cell TEXT NOT NULL, added INTEGER NOT NULL,
            PRIMARY KEY(lat, lon, mask, source, operator, hz, cell))""")
        indexCells(db)
    }

    fun indexCells(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS station_cell ON stations(cell,added)")
    }

    private fun count(db: SQLiteDatabase, since: Long): Int =
        db.rawQuery("SELECT count(*) FROM stations WHERE added>=?", arrayOf(since.toString())).use {
            it.moveToFirst()
            it.getInt(0)
        }

    /** Inserts and capacity checks are atomic. A bad import never replaces older data. */
    fun add(db: SQLiteDatabase, stations: List<Station>, now: Long): Int {
        require(stations.size in 1..MAX_STATIONS)
        val since = dayStart(now, 30)
        db.beginTransaction()
        try {
            db.delete("stations", "added < ?", arrayOf(since.toString()))
            val before = count(db, since)
            db.compileStatement("INSERT OR REPLACE INTO stations VALUES(?,?,?,?,?,?,?,?,?)").use { insert ->
                for (s in stations) {
                    require(s.source != SiteSource.PARK)
                    insert.bindLong(1, s.latE6.toLong())
                    insert.bindLong(2, s.lonE6.toLong())
                    insert.bindLong(3, s.mask.toLong())
                    insert.bindString(4, s.name)
                    insert.bindString(5, s.source.name)
                    insert.bindString(6, s.operator.name)
                    insert.bindLong(7, s.frequencyHz)
                    insert.bindString(8, s.cell)
                    insert.bindLong(9, now)
                    insert.executeInsert()
                }
            }
            val after = count(db, since)
            require(after <= MAX_STATIONS)
            db.setTransactionSuccessful()
            return after - before
        } finally { db.endTransaction() }
    }

    fun forCell(db: SQLiteDatabase, visit: Observation, since: Long, until: Long = Long.MAX_VALUE): SitePin? {
        val cell = visit.signal.cell ?: return null
        val service = visit.signal.siteMask
        if (cell.length != 12 || service == 0) return null
        val sql = "SELECT DISTINCT lat,lon FROM stations WHERE added BETWEEN ? AND ? AND source='CSV' " +
            "AND cell=? AND (mask & ?) != 0 LIMIT 2"
        return db.rawQuery(sql, arrayOf(since.toString(), until.toString(), cell, service.toString())).use { c ->
            if (c.count != 1 || !c.moveToFirst()) null
            else SitePin(Position(c.getInt(0) / 1e6, c.getInt(1) / 1e6, 0, 0), PinSource.UPLOAD)
        }
    }

    fun layer(db: SQLiteDatabase, visit: Observation, area: Candidate?, since: Long, parks: List<Station>): StationLayer {
        val phone = requireNotNull(visit.point)
        val center = area?.center?.coordinates() ?: phone
        // 0.03 degrees spans at least 2 km anywhere in this dataset.
        val args = arrayOf(since.toString(),
            ((minOf(phone.lat, center.lat) - .03) * 1e6).toLong().toString(),
            ((maxOf(phone.lat, center.lat) + .03) * 1e6).toLong().toString(),
            ((minOf(phone.lon, center.lon) - .03) * 1e6).toLong().toString(),
            ((maxOf(phone.lon, center.lon) + .03) * 1e6).toLong().toString())
        val extra = db.rawQuery("SELECT lat,lon,mask,name,source,operator,hz,cell FROM stations WHERE " +
            "added>=? AND lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?", args).use { c ->
            buildList {
                while (c.moveToNext()) add(Station(c.getInt(0), c.getInt(1), c.getInt(2), c.getString(3),
                    SiteSource.valueOf(c.getString(4)), Operator.valueOf(c.getString(5)), c.getLong(6), c.getString(7)))
            }
        }
        return matchStations(visit, area, parks.asSequence() + extra.asSequence(), count(db, since))
    }
}
