package kr.sacheck.android

import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin

class NrHistoryDeviceTest {
    private val journal get() = Journal.get(InstrumentationRegistry.getInstrumentation().targetContext)
    private val line = Line(7, "모의 SIM")
    private val center = Position(37.50, 127.0, 8, 0)
    private val now = 1_700_000_000_000L
    private val from = dayStart(now, 30)
    private val aliases = CellAliases(ByteArray(32) { it.toByte() })
    private val first = cell(1)
    private val second = cell(2)
    private val key = key(first)

    private fun cell(sector: Int, tac: Int = 100) =
        requireNotNull(CellReference.from(Rat.NR, "450", "08", (1L shl 35) + sector, tac, 11))

    private fun key(cell: CellReference) =
        SurveyKey(line.id, requireNotNull(aliases.label(Rat.NR, cell.mcc, cell.mnc, cell.id)), 630000, Rat.NR)

    private fun signal(k: SurveyKey) = Signal(Mode.SA, "n78", k.cell, k.channel)

    @Test fun versionSixAndPreSnapshotRowsContributeWithoutChangingTheOriginalRecord() {
        SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?).use { db ->
            ObservationStore.create(db)
            SurveyStore.create(db)
            StationStore.create(db)
            val prior = Observation(line, from, signal(key), null, center)
            ObservationStore.insert(db, prior)
            val path = oneSided(center, now - 200_000)
            path.forEachIndexed { i, sample ->
                // The first half only has legacy movement measurements. The second half
                // only has signal-bearing handover snapshots. Include one duplicate.
                if (i <= 6) SurveyStore.insert(db, key, sample)
                if (i >= 6) ObservationStore.insert(db, Observation(line, sample.wall, signal(key), null,
                    sample.point, TowerSnapshot(null, sample.dbm, null, null, NrQuality(-12, 12), 1)))
            }
            val old = ObservationStore.page(db, from, now, line.id, 0, from).points
            assertEquals(prior, old.last())
            journal.onUpgrade(db, 6, 7)
            val early = analyzeNrHistory(key, center, NrStore.read(db, key, from, from))
            assertEquals(listOf(center), early.learning!!.locations)
            assertTrue(early.samples.isEmpty())
            assertNull(early.candidate)
            val data = NrStore.read(db, key, from, now)
            val combined = analyzeNrHistory(key, center, data)
            assertEquals(12, combined.withPower)
            assertTrue(combined.learning!!.qualityCount >= 5)
            assertTrue(combined.candidate!!.provisional)
            assertEquals(old, ObservationStore.page(db, from, now, line.id, 0, from).points)
            assertNull(TowerQuery.historical(old.last()).asRecorded())
            assertTrue(data.neighbours.isEmpty())
        }
    }

    @Test fun timestampsChannelsAndModesAreStrictEvenWhenTheAliasIsTheSame() {
        SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?).use { db ->
            journal.onCreate(db)
            val sample = SurveySample(center, now, -82, null, quality = NrQuality(-10, 15))
            for (candidate in listOf(key.copy(sub = 9), key.copy(channel = 621000), key.copy(rat = Rat.LTE),
                key.copy(cell = key.cell.take(8)), key(second))) {
                SurveyStore.insert(db, candidate, sample)
            }
            val snapshot = TowerSnapshot(null, -77, null, null, null, 0)
            val base = Observation(line, now, signal(key), null, center, snapshot)
            for (s in listOf(signal(key).copy(mode = Mode.NSA), signal(key).copy(mode = Mode.LTE),
                signal(key).copy(channel = null), signal(key).copy(channel = 629999)))
                ObservationStore.insert(db, base.copy(signal = s))
            ObservationStore.insert(db, base.copy(line = Line(11, "other")))
            for (at in listOf(from - 1, now + 1)) {
                ObservationStore.insert(db, base.copy(at = at))
                SurveyStore.insert(db, key, sample.copy(wall = at))
            }
            assertTrue(NrStore.read(db, key, from, now).samples.isEmpty())
            ObservationStore.insert(db, base.copy(at = from))
            SurveyStore.insert(db, key, sample)
            val history = NrStore.read(db, key, from, now)
            assertEquals(2, history.samples.size)
            assertEquals(1, analyzeNrHistory(key, center, history).samples.size)
        }
    }

    @Test fun onlyTwoWaySiblingCellsWithConsistentTokenCanShareEvidence() {
        SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?).use { db ->
            journal.onCreate(db)
            val peer = key(second)
            assertEquals(aliases.family(first), aliases.family(second))
            assertNotEquals(aliases.family(first), aliases.family(cell(1, 200)))
            assertNotEquals(aliases.family(first), aliases.family(cell(16385)))
            assertNull(aliases.family(cell(1, 0)))
            NrStore.remember(db, key, from, first, aliases)
            NrStore.remember(db, peer, from, first, aliases) // wrong full NCI
            NrStore.remember(db, peer, from, second, CellAliases(ByteArray(32) { 5 }))
            fun count() = db.rawQuery("SELECT count(*) FROM nr_family", null).use { it.moveToFirst(); it.getInt(0) }
            assertEquals(1, count())
            NrStore.remember(db, peer, from, second, aliases)
            SurveyStore.insert(db, peer, SurveySample(center, from, -79, null))
            val change = Observation(line, from, signal(key), signal(peer), center)
            ObservationStore.insert(db, change)
            assertTrue(NrStore.read(db, key, from, now).neighbours.isEmpty())
            ObservationStore.insert(db, change.copy(signal = signal(peer), before = signal(key), at = now - 1))
            assertTrue(NrStore.read(db, key, from, now - 2).neighbours.isEmpty())
            assertEquals(-79, NrStore.read(db, key, from, now).neighbours.single().single().dbm)
            NrStore.remember(db, peer, now, cell(2, 200), aliases)
            assertTrue(NrStore.read(db, key, from, now).neighbours.isEmpty())
            db.rawQuery("SELECT family,cell FROM nr_family", null).use { c ->
                while (c.moveToNext()) {
                    assertTrue(c.getString(0).matches(Regex("[A-F0-9]{12}")))
                    assertNotEquals(c.getString(0), c.getString(1))
                }
            }
            Journal.deleteCellHistory(db, arrayOf((from + 1).toString()))
            assertEquals(1, count())
            assertTrue(SurveyStore.read(db, peer, from, now).isEmpty())
            Journal.deleteCellHistory(db)
            assertEquals(0, count())
            assertEquals(0, ObservationStore.page(db, from, now, null, 0, from).total)
        }
    }
}

internal fun oneSided(center: Position, start: Long, bearing: Int = 0, baseline: Int = -70): List<SurveySample> {
    val radii = listOf(130, 410, 190, 330, 100, 270, 460, 160, 350, 90, 230, 400)
    return radii.mapIndexed { i, radius ->
        val t = Math.toRadians(bearing + 120 * (i / 11.0 - .5))
        val p = center.copy(lat = center.lat + radius * sin(t) / METRES_PER_DEGREE,
            lon = center.lon + radius * cos(t) / (METRES_PER_DEGREE * cos(Math.toRadians(center.lat))))
        SurveySample(p, start + i * 15000, (baseline - 32 * log10(radius / 100.0)).roundToInt(), null)
    }
}
