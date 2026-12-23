package com.autodrive.radiomaroc

import android.content.Context
import android.util.AtomicFile
import com.autodrive.launcher.RadioBrowser
import com.autodrive.launcher.RadioCatalogue
import com.autodrive.launcher.RadioStation
import com.autodrive.launcher.readUpTo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.Collator
import java.util.Locale

internal class StationDirectory(context: Context) {
    data class Query(val country: String, val name: String, val sort: StationSort = StationSort.DEFAULT)
    data class Page(val stations: List<RadioStation>, val nextOffset: Int?)

    private val folder = File(context.filesDir, "radio-directory")
    private val userAgent = "RadioMarocCoran/" + context.packageManager.getPackageInfo(context.packageName, 0).versionName

    fun cached(country: String): List<RadioStation> = synchronized(cacheLock) {
        runCatching {
            val bytes = cache(country).openRead().use { it.readUpTo(CACHE_LIMIT + 1) }
            if (bytes.size > CACHE_LIMIT) emptyList() else decode(bytes.toString(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    fun fetch(query: Query, offset: Int): Page {
        require(query.country in codes)
        val name = URLEncoder.encode(query.name.trim().take(80), Charsets.UTF_8.name())
        val order = when (query.sort) {
            StationSort.NAME_ASC -> "name&reverse=false"
            else -> "clickcount&reverse=true"
        }
        val path = "stations/search?countrycode=${query.country}&name=$name&hidebroken=true" +
            "&order=$order&limit=$PAGE_SIZE&offset=$offset"
        val page = RadioBrowser.read(path, userAgent) { parsePage(it, query.country, offset) }
        if (offset == 0 && query.name.isBlank() && query.sort.let { it == StationSort.DEFAULT || it == StationSort.CUSTOM } &&
            page.stations.isNotEmpty()) {
            synchronized(cacheLock) {
                runCatching {
                    val file = cache(query.country)
                    folder.mkdirs()
                    val stream = file.startWrite()
                    try {
                        stream.write(encode(page.stations).toByteArray())
                        file.finishWrite(stream)
                    } catch (error: Exception) {
                        file.failWrite(stream)
                        throw error
                    }
                }
            }
        }
        return page
    }

    private fun cache(country: String): AtomicFile {
        require(country in codes)
        return AtomicFile(File(folder, "$country.json"))
    }

    companion object {
        private const val PAGE_SIZE = 100
        private const val CACHE_LIMIT = 512 * 1024
        private val cacheLock = Any()
        // Entries checked against the broadcast identity, media response and HTTPS availability.
        private val rejectedMoroccoUrls = setOf(
            "https://d3ctxlq1ktw2nl.cloudfront.net/production/2022-0-3/240607172-44100-2-afb2485b0c30e.mp3",
            "https://stream.radio.co/s8cc7a5da4/listen",
            "https://a2.asurahosting.com:6100/radio.mp3",
            "https://asmaki.ma:8000/radio.mp3",
            "https://stream.bodkas.com/playlist?id=chadafmradio",
            "https://vdo.ninja/?view=9rhx6u2",
            "https://broadcast.ice.infomaniak.ch/aswat-high.mp3",
        )
        private val rejectedMoroccoNames = listOf(
            "Aziz Mustaphi", "Rap Lbeldi Maroc - Hip Hop Music from Morocco FR AR",
            "Radio Plus Agadir FM 92.4", "Radio Atbir", "radio yan plus", "ACHKID FM",
            "MA:-Hit Radio Maroc", "MRC:-Hip Hop Soul Radio Radio Music",
            // A bar's music playlist, not a radio station; a tribute webradio to the Lebanese singer Fayrouz.
            "Kabana Rooftop Marrakech", "Fayroz",
            // Extra channels of the Radio Adwaa webradio; its main channel (FM 2) stays.
            "Radio Adwaa FM 6", "Radio Adwaa Music 3", "Radio Adwaa ATFAL 4", "Adwaafm",
        ).map { RadioCatalogue.searchKey(RadioCatalogue.cleanName(it)) }.toSet()

        fun isEligible(station: RadioStation): Boolean = station.countryCode != "MA" ||
            (station.url !in rejectedMoroccoUrls && !station.url.startsWith("https://radio.yabiladi.com:") &&
                StationFamilies.directoryKey(station) !in rejectedMoroccoNames)

        val codes: Set<String> = Locale.getISOCountries().toSet() + "XK"
        /** In the order of their French names: slow to sort, so only once a list of countries is opened. */
        val countries: List<String> by lazy {
            codes.sortedWith(compareBy(Collator.getInstance(Locale.FRENCH), ::countryName))
        }

        fun countryName(code: String): String =
            if (code == "XK") "Kosovo" else Locale.Builder().setRegion(code).build().getDisplayCountry(Locale.FRENCH)

        fun parsePage(json: String, country: String, offset: Int): Page {
            val rows = JSONArray(json)
            val stations = (0 until minOf(rows.length(), PAGE_SIZE)).mapNotNull { index ->
                val row = rows.optJSONObject(index) ?: return@mapNotNull null
                if (row.optString("countrycode") != country || row.optInt("lastcheckok") != 1) return@mapNotNull null
                val url = RadioStation.validUrl(row.optString("url_resolved"))
                    ?: RadioStation.validUrl(row.optString("url")) ?: return@mapNotNull null
                val name = RadioCatalogue.cleanName(row.optString("name").take(512)).ifBlank { return@mapNotNull null }
                RadioCatalogue.polish(RadioStation(name, url, logoUrl = RadioStation.validUrl(row.optString("favicon")),
                    tags = RadioCatalogue.parseTags(row.optString("tags")), countryCode = country,
                    isHls = row.optInt("hls") == 1,
                    directoryClicks = row.optInt("clickcount", -1).takeIf { it >= 0 }))
            }.filter(::isEligible).distinctBy { it.url }
            return Page(stations, if (rows.length() >= PAGE_SIZE) offset + PAGE_SIZE else null)
        }

        fun encode(stations: List<RadioStation>): String = JSONArray(stations.map {
            JSONObject().put("name", it.name).put("url", it.url).put("country", it.countryCode)
                .put("logo", it.logoUrl.orEmpty()).put("tags", it.tags.joinToString(",")).put("hls", it.isHls)
                .put("clickcount", it.directoryClicks)
        }).toString()

        fun decode(json: String): List<RadioStation> = runCatching {
            val rows = JSONArray(json)
            (0 until rows.length()).mapNotNull { index ->
                val row = rows.optJSONObject(index) ?: return@mapNotNull null
                val name = RadioCatalogue.cleanName(row.optString("name").take(512)).ifBlank { return@mapNotNull null }
                val url = RadioStation.validUrl(row.optString("url")) ?: return@mapNotNull null
                val country = row.optString("country").takeIf { it in codes } ?: return@mapNotNull null
                RadioStation(name, url, logoUrl = RadioStation.validUrl(row.optString("logo")),
                    tags = RadioCatalogue.parseTags(row.optString("tags")), countryCode = country,
                    isHls = row.optBoolean("hls"),
                    directoryClicks = row.optInt("clickcount", -1).takeIf { it >= 0 })
            }.filter(::isEligible).distinctBy { it.url }
        }.getOrDefault(emptyList())
    }
}
