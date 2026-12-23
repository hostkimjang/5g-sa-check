package kr.sacheck.android

import android.net.Uri
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Query only a user-chosen park and filters. Never send a fix, SIM or cell identifier. */
internal class ParkQuery(
    val kind: Int, val park: String, val operator: Operator, val mask: Int
) {
    init {
        require(kind in 1..3 && mask in 1..2)
        require(park.matches(Regex("[가-힣]{1,18}")))
    }
    val title get() = park + listOf("국립공원", "도립공원", "군립공원")[kind - 1]
    fun request(key: String, page: Int): Uri = Uri.parse("https://spectrummap.kr/openapiNew.do").buildUpon()
        .appendQueryParameter("key", key).appendQueryParameter("searchId", "07")
        .appendQueryParameter("type", "json").appendQueryParameter("SCH_CD", "MOBILE")
        .appendQueryParameter("PARK_CD", kind.toString()).appendQueryParameter("QUERY", park)
        .appendQueryParameter("CUS_CD", operator.name)
        .appendQueryParameter("SERVICE_CD", if (mask == 1) "4G" else "5G")
        .appendQueryParameter("pIndex", page.toString()).appendQueryParameter("pSize", "1000").build()

    fun parse(json: String): List<Station> {
        val body = JSONObject(json)
        when (body.getString("RESULT_CODE")) {
            "INFO-000", "INFO-100" -> Unit
            "INFO-200" -> return emptyList()
            "ERROR-290", "INFO-300" -> throw StationInputError("전파누리 인증키가 유효하지 않거나 사용이 제한됐어요.")
            "ERROR-337" -> throw StationInputError("전파누리 일일 조회 한도에 도달했어요.")
            else -> throw StationInputError("전파누리에서 조회를 처리하지 못했어요. 공원명과 승인 상태를 확인해 주세요.")
        }
        val array = body.getJSONArray("RESULT")
        require(array.length() <= 1000)
        return List(array.length()) { i ->
            val entry = array.getJSONObject(i)
            // RDS_PMS_NO is a licence, never a CI/NCI. Ignore it, addresses and descriptive text.
            Station(stationE6(entry.getString("LAT"), true), stationE6(entry.getString("LON"), false),
                mask, title, SiteSource.API, operator, entry.optLong("FRQ_HZ", 0))
        }
    }

    fun fetch(key: String): List<Station> {
        val result = linkedSetOf<Station>()
        for (page in 1..5) {
            if (Thread.interrupted()) throw InterruptedException()
            val api = URL(request(key, page).toString()).openConnection() as HttpsURLConnection
            val rows = try {
                api.instanceFollowRedirects = false
                api.useCaches = false
                api.connectTimeout = 8000
                api.readTimeout = 12000
                api.setRequestProperty("Cache-Control", "no-store")
                api.setRequestProperty("Accept", "application/json")
                if (api.responseCode != 200) throw StationInputError("전파누리에 연결하지 못했어요. 잠시 뒤 다시 시도하세요.")
                parse(api.inputStream.use { it.stationText(2 * 1024 * 1024) })
            } finally { api.disconnect() }
            result.addAll(rows)
            if (rows.size < 1000) return result.toList()
        }
        throw StationInputError("조회 결과가 많아요. 통신사와 공원 이름을 확인해 주세요.")
    }
}
