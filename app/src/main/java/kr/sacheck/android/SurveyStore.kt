package kr.sacheck.android

import android.database.sqlite.SQLiteDatabase

internal object SurveyStore {
    const val MAX_READ = 600
    fun create(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE survey (
            sub INTEGER NOT NULL, cell TEXT NOT NULL, channel INTEGER NOT NULL, rat TEXT NOT NULL,
            at INTEGER NOT NULL, lat REAL NOT NULL, lon REAL NOT NULL, accuracy INTEGER NOT NULL,
            dbm INTEGER, ta INTEGER, tower TEXT)""")
        db.execSQL("CREATE INDEX survey_key ON survey(sub,cell,channel,rat,at)")
        db.execSQL("CREATE INDEX survey_time ON survey(at)")
    }

    fun insert(db: SQLiteDatabase, key: SurveyKey, sample: SurveySample) {
        val p = sample.point
        // Prior versions only stored timing values for LTE. RAT is part of the key.
        val timing = if (key.rat == Rat.NR) sample.nrIndex else sample.ta
        db.execSQL("INSERT INTO survey VALUES(?,?,?,?,?,?,?,?,?,?,?)", arrayOf<Any?>(
            key.sub, key.cell, key.channel, key.rat.name, sample.wall, p.lat, p.lon, p.accuracy, sample.dbm, timing,
            sample.snapshot?.encode()
        ))
    }

    fun read(db: SQLiteDatabase, key: SurveyKey, from: Long, end: Long,
             snapshots: Boolean = true): List<SurveySample> {
        val args = arrayOf(key.sub.toString(), key.cell, key.channel.toString(), key.rat.name,
            from.toString(), end.toString())
        val column = if (snapshots) "tower" else "NULL"
        return db.rawQuery("SELECT lat,lon,accuracy,at,dbm,ta,$column FROM survey WHERE sub=? AND cell=? " +
            "AND channel=? AND rat=? AND at BETWEEN ? AND ? ORDER BY at DESC LIMIT $MAX_READ", args).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val p = Position(c.getDouble(0), c.getDouble(1), c.getInt(2), 0)
                    val timing = if (c.isNull(5)) null else c.getInt(5)
                    val saved = TowerSnapshot.decode(c.getString(6))
                    if (p.valid) add(SurveySample(p, c.getLong(3), if (c.isNull(4)) null else c.getInt(4),
                        timing?.takeIf { key.rat == Rat.LTE && it in 0..1282 },
                        timing?.takeIf { key.rat == Rat.NR && it in 1..3846 },
                        saved?.quality.takeIf { key.rat == Rat.NR }, saved))
                }
            }
        }
    }
}
