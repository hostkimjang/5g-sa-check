package kr.sacheck.android

import android.database.sqlite.SQLiteDatabase

/** Local joins only. A stored snapshot contributes its measured fields, never its estimated coordinates. */
internal object NrStore {
    fun create(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE nr_family (
            sub INTEGER NOT NULL, cell TEXT NOT NULL, channel INTEGER NOT NULL,
            at INTEGER NOT NULL, family TEXT NOT NULL, PRIMARY KEY(sub,cell,channel,at))""")
        db.execSQL("CREATE INDEX nr_time ON nr_family(at)")
        db.execSQL("CREATE INDEX nr_group ON nr_family(sub,family,channel,at)")
        db.execSQL("CREATE INDEX observation_cell ON observations(sub,cell,mode,channel,at)")
    }

    fun remember(db: SQLiteDatabase, key: SurveyKey, at: Long, ref: CellReference, aliases: CellAliases) {
        if (key.rat != Rat.NR || ref.rat != Rat.NR ||
            aliases.label(Rat.NR, ref.mcc, ref.mnc, ref.id) != key.cell) return
        val family = aliases.family(ref) ?: return
        db.execSQL("INSERT OR IGNORE INTO nr_family VALUES(?,?,?,?,?)",
            arrayOf<Any>(key.sub, key.cell, key.channel, at, family))
    }

    private fun family(db: SQLiteDatabase, key: SurveyKey, from: Long, end: Long): String? {
        val sql = "SELECT DISTINCT family FROM nr_family WHERE sub=? AND cell=? AND channel=? AND at BETWEEN ? AND ? LIMIT 2"
        return db.rawQuery(sql, arrayOf(key.sub.toString(), key.cell, key.channel.toString(),
            from.toString(), end.toString())).use { if (it.count == 1 && it.moveToFirst()) it.getString(0) else null }
    }

    // The same 22 high bits can cover multiple sites. Require repeated evidence of proximity
    // (a change in both directions), same carrier/area/channel and no conflicting membership.
    private fun neighbours(db: SQLiteDatabase, key: SurveyKey, from: Long, end: Long): List<SurveyKey> {
        val token = family(db, key, from, end) ?: return emptyList()
        val sql = """SELECT DISTINCT n.cell FROM nr_family n WHERE n.sub=? AND n.family=? AND n.channel=?
            AND n.at BETWEEN ? AND ? AND n.cell!=?
            AND EXISTS (SELECT 1 FROM observations o WHERE o.sub=n.sub AND o.cell=n.cell AND o.oldcell=?
                AND o.mode='SA' AND o.oldmode='SA' AND o.channel=n.channel AND o.oldchannel=n.channel
                AND o.lat IS NOT NULL AND o.at BETWEEN ? AND ?)
            AND EXISTS (SELECT 1 FROM observations o WHERE o.sub=n.sub AND o.cell=? AND o.oldcell=n.cell
                AND o.mode='SA' AND o.oldmode='SA' AND o.channel=n.channel AND o.oldchannel=n.channel
                AND o.lat IS NOT NULL AND o.at BETWEEN ? AND ?) ORDER BY n.cell LIMIT 3"""
        val args = arrayOf(key.sub.toString(), token, key.channel.toString(), from.toString(), end.toString(), key.cell,
            key.cell, from.toString(), end.toString(), key.cell, from.toString(), end.toString())
        val keys = db.rawQuery(sql, args).use { c ->
            buildList { while (c.moveToNext()) add(key.copy(cell = c.getString(0))) }
        }
        if (keys.size > 2) return emptyList()
        return keys.filter { family(db, it, from, end) == token }
    }

    private fun sameCell(db: SQLiteDatabase, key: SurveyKey, from: Long, end: Long): SurveyHistory {
        val data = SurveyStore.read(db, key, from, end).toMutableList()
        val locations = mutableListOf<Position>()
        val args = arrayOf(key.sub.toString(), key.cell, key.channel.toString(), from.toString(), end.toString())
        val sql = """SELECT lat,lon,accuracy,age,at,tower FROM observations
            WHERE sub=? AND cell=? AND mode='SA' AND channel=? AND lat IS NOT NULL AND lon IS NOT NULL
            AND at BETWEEN ? AND ? ORDER BY at DESC LIMIT ${SurveyStore.MAX_READ}"""
        db.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                val p = Position(c.getDouble(0), c.getDouble(1), c.getInt(2), c.getInt(3))
                if (!p.valid) continue
                val snapshot = TowerSnapshot.decode(c.getString(5))
                if (snapshot != null && (snapshot.dbm != null || snapshot.nrIndex != null) &&
                    p.age <= MEASURE_AGE / 1000 && p.accuracy <= 35) {
                    data.add(SurveySample(p, c.getLong(4), snapshot.dbm, null, snapshot.nrIndex, snapshot.quality, snapshot))
                } else locations.add(p)
            }
        }
        return SurveyHistory(data, locations)
    }

    fun read(db: SQLiteDatabase, key: SurveyKey, from: Long, end: Long): SurveyHistory {
        require(key.rat == Rat.NR)
        val main = sameCell(db, key, from, end)
        return main.copy(neighbours = neighbours(db, key, from, end).map { sameCell(db, it, from, end).samples })
    }
}
