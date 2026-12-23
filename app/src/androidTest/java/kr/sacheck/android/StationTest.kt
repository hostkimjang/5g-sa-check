package kr.sacheck.android

import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class StationTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val park = ParkQuery(1, "북한산", Operator.KT, 2)
    private val now = 1_700_000_000_000L
    private val phone = Position(37.64284, 127.00354, 7, 0)
    private val visit = Observation(Line(1, "SIM 1 · KT"), now, Signal(Mode.SA, "n78", "FF001234AABB", 637000), null, phone)

    @Test fun packagedParkSnapshotContainsOnlyTheReviewedCoordinates() {
        val all = ctx.assets.open(PARK_FILE).bufferedReader().useLines { it.map(Station::park).toList() }
        assertEquals(4797, all.size)
        assertEquals(all.size, all.distinctBy { it.latE6 to it.lonE6 }.size)
        assertEquals(1234, all.count { it.mask == 3 })
        assertEquals(3010, all.count { it.mask == 1 })
        assertEquals(553, all.count { it.mask == 2 })
        assertTrue(all.all { it.cell.isEmpty() && it.operator == Operator.ALL && it.name.endsWith("공원") })
        val focus = Position(37.641684, 127.001698, 1, 0)
        val layer = matchStations(visit, Candidate(focus.project(), 150, 30_000_000.0, 8, nr = true), all.asSequence())
        val primary = layer.nearby.first()
        assertEquals("북한산국립공원", primary.station.name)
        assertEquals(0, primary.centerDistance)
        assertTrue(primary.inside && !primary.sameCode)
        assertTrue(layer.total > layer.nearby.size)
    }

    @Test fun databaseUpgradeRetainsOldObservationsSeparatesNrAndCleansUpAddedSites() {
        SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?).use { db ->
            ObservationStore.create(db)
            SurveyStore.create(db)
            ObservationStore.insert(db, visit)
            val key = requireNotNull(SurveyKey.from(visit.line, visit.signal))
            val old = SurveySample(phone, now, -71, null)
            SurveyStore.insert(db, key, old)
            Journal.get(ctx).onUpgrade(db, 4, 5)
            SurveyStore.insert(db, key, old.copy(wall = now + 10, nrIndex = 7))
            val samples = SurveyStore.read(db, key, 1, now + 20)
            assertEquals(listOf(7, null), samples.map { it.nrIndex })
            assertTrue(samples.all { it.ta == null })
            assertEquals(1, db.rawQuery("SELECT count(*) FROM observations", null).use { it.moveToFirst(); it.getInt(0) })
            val s = Station(37_641_684, 127_001_698, 2, "기기", SiteSource.PIN)
            assertEquals(1, StationStore.add(db, listOf(s), now))
            assertEquals(0, StationStore.add(db, listOf(s), now + 10))
            fun list(since: Long) = StationStore.layer(db, visit, null, since, emptyList())
            assertEquals(1, list(now).total)
            assertEquals(0, list(now + 20).custom)
            assertThrows(IllegalArgumentException::class.java) {
                StationStore.add(db, listOf(s.copy(latE6 = 37_641_685), s.copy(source = SiteSource.PARK)), now)
            }
            assertEquals(1, list(now).custom)
            assertEquals(1, StationStore.add(db, listOf(s), now + 35 * 86400000L))
            assertEquals(1, list(now).custom)
        }
    }

    @Test fun explicitQueryContainsOnlyEnteredParkFiltersAndNoMeasurements() {
        val uri = park.request("TEST +&/", 2)
        assertEquals("https", uri.scheme)
        assertEquals("spectrummap.kr", uri.host)
        assertEquals("/openapiNew.do", uri.path)
        assertEquals(setOf("key", "searchId", "type", "SCH_CD", "PARK_CD", "QUERY", "CUS_CD", "SERVICE_CD",
            "pIndex", "pSize"), uri.queryParameterNames)
        assertEquals("TEST +&/", uri.getQueryParameter("key"))
        assertEquals("북한산", uri.getQueryParameter("QUERY"))
        assertEquals("5G", uri.getQueryParameter("SERVICE_CD"))
        assertEquals("KT", uri.getQueryParameter("CUS_CD"))
        assertEquals("2", uri.getQueryParameter("pIndex"))
    }

    @Test fun spectrumErrorsNeverExposeServerTextAndLicenceNumbersNeverBecomeIds() {
        val fixture = """{"RESULT_CODE":"INFO-100","RESULT":[{"LAT":37.641684,"LON":"127.001698",
            "FRQ_HZ":3555000000,"RDS_PMS_NO":"123456789","RDS_TRS_ADR":"ignored"}]}"""
        val found = park.parse(fixture).single()
        assertEquals(3555000000L, found.frequencyHz)
        assertEquals(Operator.KT, found.operator)
        assertEquals("", found.cell)
        assertEquals(2, found.mask)
        assertEquals("북한산국립공원", found.name)
        assertEquals(found, park.parse(fixture.replace("INFO-100", "INFO-000")).single())
        assertTrue(park.parse("""{"RESULT_CODE":"INFO-200","RESULT":null}""").isEmpty())
        for (code in listOf("ERROR-290", "ERROR-337", "INFO-300", "ERROR-500")) {
            val error = assertThrows(StationInputError::class.java) {
                park.parse("""{"RESULT_CODE":"$code","RESULT_MESSAGE":"DO_NOT_DISPLAY"}""")
            }
            assertFalse(error.detail.contains("DO_NOT_DISPLAY"))
        }
    }
}
