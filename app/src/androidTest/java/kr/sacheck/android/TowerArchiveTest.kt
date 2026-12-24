package kr.sacheck.android

import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin

/** Exercise the same write path as the monitor, without a subscription or a network request. */
class TowerArchiveTest {
    private val journal get() = Journal.get(InstrumentationRegistry.getInstrumentation().targetContext)
    private val sim = Line(7, "SIM 1")
    private val phone = Position(37.5667, 126.9911, 7, 0)
    private val now = 1_700_000_000_000L
    private val code = "ABCDEF000001"
    private val signal = Signal(Mode.LTE, "B3", code, 1550)
    private val key = requireNotNull(SurveyKey.from(sim, signal))

    @Test fun upgradingEveryEarlierCellSchemaPreservesTheOriginalTimeAndNeverInventsAPin() {
        for (old in 2..5) SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?).use { db ->
            if (old >= 3) {
                db.execSQL("""CREATE TABLE observations (sub INTEGER, label TEXT, at INTEGER,
                    mode TEXT, band TEXT, cell TEXT, channel INTEGER, oldmode TEXT, oldband TEXT,
                    oldcell TEXT, oldchannel INTEGER, lat REAL, lon REAL, accuracy INTEGER, age INTEGER)""")
                db.execSQL("""INSERT INTO observations VALUES(7,'SIM 1',?,'LTE','B3',?,1550,
                    NULL,NULL,NULL,NULL,37.5667,126.9911,7,0)""", arrayOf<Any>(now, code))
            }
            if (old >= 4) {
                db.execSQL("""CREATE TABLE survey (sub INTEGER, cell TEXT, channel INTEGER, rat TEXT,
                    at INTEGER, lat REAL, lon REAL, accuracy INTEGER, dbm INTEGER, ta INTEGER)""")
                db.execSQL("INSERT INTO survey VALUES(7,?,1550,'LTE',?,37.5667,126.9911,7,-79,9)", arrayOf<Any>(code, now))
            }
            if (old >= 5) db.execSQL("CREATE TABLE stations(cell TEXT, added INTEGER)")
            journal.onUpgrade(db, old, 6)
            val visits = ObservationStore.page(db, now, now, sim.id, 0, now).points
            val measurements = SurveyStore.read(db, key, now, now)
            if (old < 3) assertTrue(visits.isEmpty()) else {
                assertEquals(Observation(sim, now, signal, null, phone), visits.single())
                assertNull(TowerQuery.historical(visits.single()).asRecorded())
            }
            if (old < 4) assertTrue(measurements.isEmpty()) else
                assertEquals(SurveySample(phone, now, -79, 9), measurements.single())
        }
    }

    @Test fun matchingAtWriteTimeResolvesTheTwoTacsWithoutStoringEitherRadioIdentity() {
        SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?).use { db ->
            journal.onCreate(db)
            listOf(42, 586).forEachIndexed { i, tac ->
                val ref = requireNotNull(CellReference.from(Rat.LTE, "450", "08", 4915459, tac, 123))
                val band = BandReading(true, "B3", code, 1550, RadioMeasure(1000, -79, 9), ref)
                val visit = Observation(sim, now + 60_000L * i, signal, null, phone)
                journal.recordLocations(db, Reading(sim, Mode.LTE, band = band), Recording.SURVEY, 1000,
                    visit, key to SurveySample(phone, visit.at, -79, 9))
            }
            val visits = ObservationStore.page(db, now, now + 60_000, sim.id, 0, now).points
            val samples = SurveyStore.read(db, key, now, now + 60_000)
            assertEquals(2, visits.size)
            assertEquals(visits.map { it.snapshot }, samples.map { it.snapshot })
            val sites = visits.map { requireNotNull(TowerQuery.historical(it).asRecorded()?.pin) }
            assertTrue(sites.all { it.areaMatched && it.source == PinSource.DATABASE })
            assertTrue(sites.first().isMls)
            assertFalse(sites.last().isMls)
            assertNotEquals(sites.first().point, sites.last().point)
            assertTrue(visits.none { it.snapshot!!.encode().contains("4915459") })
            assertEquals(sites.last(), TowerQuery.historical(visits.first(), samples.last()).asRecorded()?.pin)
        }
    }

    @Test fun movingNrWithoutTimingCanConvergeButNeverChangesTheFirstRecord() {
        SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?).use { db ->
            journal.onCreate(db)
            val data = TrialNrPath(sim, phone)
            data.record(journal, db, now)
            val visits = ObservationStore.page(db, now, now + 200_000, sim.id, 0, now).points
            val samples = SurveyStore.read(db, data.key, now, now + 200_000)
            assertEquals(2, visits.size)
            assertEquals(10, samples.size)
            assertNull(requireNotNull(visits.last().snapshot).pin)
            assertTrue(samples.takeLast(7).all { it.snapshot != null && it.snapshot?.pin == null })
            assertTrue(samples.all { it.nrIndex == null && it.quality == NrQuality(-11, 14) })
            val archive = requireNotNull(samples.first().snapshot)
            assertEquals(archive, visits.first().snapshot)
            assertTrue(archive.pin?.powerOnly == true)
            assertTrue(requireNotNull(archive.pin?.radius) >= 250)
            assertTrue(archive.pin!!.point.distanceFrom(phone) <= archive.pin!!.radius!!)
            assertNull(TowerQuery.historical(visits.first(), samples.last()).asRecorded()?.pin)
            assertTrue(SurveyStore.read(db, data.key, now, now + 200_000, snapshots = false)
                .all { it.snapshot == null })
        }
    }

    @Test fun importsAreNotRetroactiveAndErasureRemovesOnlyImportedCoordinates() {
        SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?).use { db ->
            journal.onCreate(db)
            StationStore.add(db, listOf(Station(37_565_000, 126_990_000, 1, "test", SiteSource.CSV, cell = code)), now)
            val reading = Reading(sim, Mode.LTE, band = BandReading(true, "B3", code, 1550, RadioMeasure(1000, -89, 2)))
            for (time in (now - 1)..(now + 256)) {
                journal.recordLocations(db, reading, Recording.SURVEY, 1000,
                    Observation(sim, time, signal, null, phone), key to SurveySample(phone, time, -89, 2))
            }
            val before = SurveyStore.read(db, key, now - 1, now + 256)
            assertNull(before.last().snapshot?.pin)
            assertEquals(257, before.count { it.snapshot?.pin?.source == PinSource.UPLOAD })
            Journal.deleteImportedSites(db)
            val after = SurveyStore.read(db, key, now - 1, now + 256)
            assertEquals(before.size, after.size)
            assertTrue(after.all { it.snapshot?.pin == null && it.snapshot?.ta == 2 && it.dbm == -89 })
            val visits = mutableListOf<Observation>()
            ObservationStore.read(db, now - 1, now + 256, sim.id, accept = visits::add)
            assertEquals(after.map { it.snapshot }, visits.map { it.snapshot })
            assertNull(StationStore.forCell(db, visits.first(), now - 1))
        }
    }
}

internal class TrialNrPath(private val sim: Line, private val center: Position) {
    val signal = Signal(Mode.SA, "n78", "ABCDEF000099", 630000)
    val key = requireNotNull(SurveyKey.from(sim, signal))
    val ref = requireNotNull(CellReference.from(Rat.NR, "450", "08", 34359738881L, 150000, 123))
    fun record(journal: Journal, db: SQLiteDatabase, start: Long): SurveySample {
        val samples = (0..9).map { i ->
            val angle = i * .6283
            val distance = 185.0 + (i * 149 % 485)
            val point = center.copy(lat = center.lat + sin(angle) * distance / METRES_PER_DEGREE,
                lon = center.lon + cos(angle) * distance / (METRES_PER_DEGREE * cos(Math.toRadians(center.lat))))
            val power = (-70 - 32 * log10(distance / 100) + (i % 3 - 1)).roundToInt()
            SurveySample(point, start + i * 15000, power, null, quality = NrQuality(-11, 14))
        }
        for ((i, s) in samples.withIndex()) {
            val report = RadioMeasure(1000, s.dbm, null, quality = s.quality)
            val reading = Reading(sim, Mode.SA, band = BandReading(true, signal.band, key.cell, key.channel, report, ref))
            val visit = if (i == 0 || i == samples.lastIndex) Observation(sim, s.wall, signal, null, s.point) else null
            journal.recordLocations(db, reading, Recording.SURVEY, 1000, visit, key to s)
        }
        return samples.last()
    }
}
