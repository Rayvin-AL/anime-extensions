package eu.kanade.tachiyomi.animeextension.es.doramasflix

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.burstcloudextractor.BurstCloudExtractor
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.fastreamextractor.FastreamExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamlareextractor.StreamlareExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.upstreamextractor.UpstreamExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.vudeoextractor.VudeoExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.jsoup.nodes.Document
import uy.kohesive.injekt.injectLazy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Source
abstract class Doramasflix :
    AniSource(),
    ConfigurableAnimeSource {

    private val apiUrl = "https://user-api.seriesapi.co/graphql"

    override val supportsLatest = true

    private val json: Json by injectLazy()

    companion object {
        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "[LAT]"
        private val LANGUAGE_LIST = arrayOf(
            "[ENG]", "[CAST]", "[LAT]", "[SUB]", "[POR]",
            "[COR]", "[JAP]", "[MAN]", "[TAI]", "[FIL]",
            "[IND]", "[VIET]",
        )

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Voe"
        private val SERVER_LIST = arrayOf(
            "YourUpload", "BurstCloud", "Voe", "Mp4Upload", "Doodstream",
            "Upload", "BurstCloud", "Upstream", "StreamTape", "Amazon",
            "Fastream", "Filemoon", "StreamWish", "Okru", "Streamlare",
            "Uqload",
        )

        private const val ACTION_SEARCH = "40bfef078770bc930a610d2ffa926d20ce61537bf7"
        private const val ACTION_EPISODES = "40dc055603a564d41cbe0f68b04188f555d2d8b38b"

        private val DATE_FORMATTER by lazy {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ENGLISH)
        }
    }

    private val preferences by getPreferencesLazy()

    private val popularRequestHeaders by lazy {
        val host = baseUrl.toHttpUrl().host
        Headers.headersOf(
            "accept", "application/graphql-response+json,application/json;q=0.9",
            "content-type", "application/json",
            "origin", baseUrl,
            "referer", "$baseUrl/",
            "x-brand-host", host,
            "x-forwarded-host", host,
        )
    }

    private fun nextActionHeaders(actionId: String, refererPath: String = "/"): Headers = Headers.headersOf(
        "accept", "text/x-component",
        "content-type", "text/plain;charset=UTF-8",
        "next-action", actionId,
        "origin", baseUrl,
        "referer", "$baseUrl$refererPath",
    )

    private fun externalOrInternalImg(url: String, isThumb: Boolean = false): String = if (url.contains("https")) {
        url
    } else if (url.isBlank()) {
        ""
    } else if (isThumb) {
        "https://image.tmdb.org/t/p/w220_and_h330_face$url"
    } else {
        "https://image.tmdb.org/t/p/w500$url"
    }

    private fun extractRscJsonPayload(responseString: String): JsonObject? {
        val line = responseString.lines().firstOrNull { it.startsWith("1:") }?.removePrefix("1:")
            ?: return null
        return runCatching { json.decodeFromString<JsonObject>(line) }.getOrNull()
    }

    private fun extractNextFlightData(document: Document): String {
        val sb = StringBuilder()
        document.select("script").forEach { script ->
            val data = script.data()
            if (data.contains("self.__next_f.push")) {
                Regex("""self\.__next_f\.push\(\[\d+,"((?:\\.\vert{}[^"\\])*)"\]\)""").findAll(data).forEach { match ->
                    val unescaped = runCatching {
                        json.decodeFromString<JsonPrimitive>("\"${match.groupValues[1]}\"").content
                    }.getOrDefault("")
                    sb.append(unescaped)
                }
            }
        }
        return sb.toString()
    }

    private fun detailsParse(document: Document): SAnime {
        val anime = SAnime.create()
        val flightData = extractNextFlightData(document)

        val titleMeta = document.selectFirst("meta[property=og:title]")?.attr("content")
            ?.substringBefore(" - ")?.trim()
        val descMeta = document.selectFirst("meta[name=description]")?.attr("content")
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")
        val imgMeta = document.selectFirst("meta[property=og:image]")?.attr("content")

        if (!titleMeta.isNullOrBlank()) anime.title = titleMeta
        if (!descMeta.isNullOrBlank()) anime.description = descMeta
        if (!imgMeta.isNullOrBlank()) anime.thumbnail_url = imgMeta

        if (flightData.isNotEmpty()) {
            val overviewMatch = Regex(""""overview":"((?:\\.|[^"\\])*)"""").find(flightData)
            if (overviewMatch != null) {
                val overview = runCatching {
                    json.decodeFromString<JsonPrimitive>("\"${overviewMatch.groupValues[1]}\"").content
                }.getOrNull()
                if (!overview.isNullOrBlank()) anime.description = overview
            }

            val posterMatch = Regex(""""poster_path":"(/[^"]+\.(?:jpg|png|webp))"""").find(flightData)
            if (posterMatch != null) {
                anime.thumbnail_url = externalOrInternalImg(posterMatch.groupValues[1])
            }

            val genres = Regex(""""genres":\[(.*?)\]""").find(flightData)?.groupValues?.get(1)?.let { arr ->
                Regex(""""name":"([^"]+)"""").findAll(arr).map { it.groupValues[1] }.distinct().joinToString()
            }
            if (!genres.isNullOrBlank()) anime.genre = genres

            val isMovie = document.location().contains("peliculas-online")
            anime.status = if (isMovie) SAnime.COMPLETED else SAnime.UNKNOWN
        }

        return anime
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val updatedAnime = if (fetchDetails) {
            client.newCall(GET("$baseUrl${anime.url}", headers)).awaitSuccess().use { detailsParse(it.asJsoup()) }
                .apply { url = anime.url }
        } else {
            anime
        }
        val updatedEpisodes = if (fetchEpisodes) {
            client.newCall(episodeRequest(anime)).awaitSuccess().use { episodesParse(it, anime) }
        } else {
            episodes
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun episodeRequest(anime: SAnime): Request {
        val id = anime.url.substringAfter("?id=")
        val path = anime.url.substringBefore("?")
        return if (anime.url.contains("peliculas-online")) {
            GET(baseUrl + anime.url, headers)
        } else {
            val host = baseUrl.toHttpUrl().host
            val payload = """[{"serie_id":"$id","season_number":1,"page":1,"limit":100,"sort":"NUMBER_ASC","excludedLabelSlugs":"${'$'}undefined","brandHost":"$host"}]"""
            POST(
                "$baseUrl$path?id=$id&season=1",
                nextActionHeaders(ACTION_EPISODES, path),
                payload.toRequestBody("text/plain;charset=UTF-8".toMediaType()),
            )
        }
    }

    private suspend fun episodesParse(response: Response, anime: SAnime): List<SEpisode> {
        if (response.request.url.toString().contains("peliculas-online")) {
            return listOf(
                SEpisode.create().apply {
                    episode_number = 1F
                    name = "Película"
                    setUrlWithoutDomain(response.request.url.toString())
                },
            )
        }

        val id = anime.url.substringAfter("?id=")
        val path = anime.url.substringBefore("?")
        val host = baseUrl.toHttpUrl().host
        val allEpisodes = mutableListOf<SEpisode>()
        val currentDate = Date().time

        var currentResponseBody = response.body.string()
        var season = 1

        while (season <= 20) {
            val rootJson = extractRscJsonPayload(currentResponseBody) ?: break
            val items = rootJson["items"]?.jsonArray ?: break
            if (items.isEmpty()) break

            var isUpcoming = false
            items.forEachIndexed { idx, epElem ->
                val epObj = epElem.jsonObject
                val slug = epObj["slug"]?.jsonPrimitive?.content ?: return@forEachIndexed
                val epNum = epObj["episode_number"]?.jsonPrimitive?.intOrNull ?: (idx + 1)
                val seasonNum = epObj["season_number"]?.jsonPrimitive?.intOrNull ?: season
                val rawName = epObj["name"]?.jsonPrimitive?.content
                val airDate = epObj["air_date"]?.jsonPrimitive?.content

                if (airDate != null && airDate.toDate() > currentDate && !isUpcoming) {
                    isUpcoming = true
                }

                val nameEp = if (rawName.isNullOrBlank()) "- Capítulo $epNum" else "- $rawName"
                allEpisodes.add(
                    SEpisode.create().apply {
                        name = "T$seasonNum - E$epNum$nameEp"
                        episode_number = epNum.toFloat()
                        date_upload = airDate?.toDate() ?: 0L
                        scanlator = if (isUpcoming) "Próximamente..." else null
                        setUrlWithoutDomain(urlSolverByType("episode", slug))
                    },
                )
            }

            season++
            val nextPayload = """[{"serie_id":"$id","season_number":$season,"page":1,"limit":100,"sort":"NUMBER_ASC","excludedLabelSlugs":"${'$'}undefined","brandHost":"$host"}]"""
            val nextResp = runCatching {
                client.newCall(
                    POST(
                        "$baseUrl$path",
                        nextActionHeaders(ACTION_EPISODES, path),
                        nextPayload.toRequestBody("text/plain;charset=UTF-8".toMediaType()),
                    ),
                ).awaitSuccess()
            }.getOrNull() ?: break

            currentResponseBody = nextResp.use { it.body.string() }
        }

        return allEpisodes.reversed()
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.newCall(latestRequest(page)).awaitSuccess().use(::latestParse)

    private fun latestParse(response: Response): AnimesPage {
        val responseString = response.body.string()
        return when {
            responseString.contains("listMovies") -> parseMovieListJson(responseString)
            else -> parsePopularJson(responseString)
        }
    }

    private fun latestRequest(page: Int): Request {
        val body = (
            "{\"operationName\":\"PaginationDorama\",\"variables\":{\"page\":$page,\"limit\":24,\"sort\":\"CREATEDAT_DESC\",\"filter\":{\"isTVShow\":false}}," + $$"\"query\":\"query PaginationDorama($sort: SortDorama,$limit: Int, $filter: FilterDoramasInput,$page: Int, $excludedLabelSlugs: [String!]) {\\n  " + $$"paginationDorama(sort: $sort, limit: $limit, filter:$filter, page: $page, excludedLabelSlugs:$excludedLabelSlugs) {\\n    count\\n    pageInfo {\\n      " +
                "currentPage\\n      hasNextPage\\n      hasPreviousPage\\n      __typename\\n    }\\n    items {\\n      _id\\n      name\\n      name_es\\n      slug\\n      " +
                "poster_path\\n      poster\\n      backdrop_path\\n      backdrop\\n      isTVShow\\n      __typename\\n    }\\n    __typename\\n  }\\n}\"}"
            ).toJsonRequestBody()
        return POST(apiUrl, popularRequestHeaders, body)
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.newCall(popularRequest(page)).awaitSuccess().use(::popularParse)

    private fun popularParse(response: Response): AnimesPage {
        val responseString = response.body.string()
        return when {
            responseString.contains("listMovies") -> parseMovieListJson(responseString)
            else -> parsePopularJson(responseString)
        }
    }

    private val languages = arrayOf(
        Pair("36", "[ENG]"),
        Pair("37", "[CAST]"),
        Pair("38", "[LAT]"),
        Pair("192", "[SUB]"),
        Pair("1327", "[POR]"),
        Pair("13109", "[COR]"),
        Pair("13110", "[JAP]"),
        Pair("13111", "[MAN]"),
        Pair("13112", "[TAI]"),
        Pair("13113", "[FIL]"),
        Pair("13114", "[IND]"),
        Pair("343422", "[VIET]"),
    )

    private fun String.getLang(): String = languages.firstOrNull { it.first == this }?.second ?: ""

    private fun parsePopularJson(jsonLine: String?): AnimesPage {
        val jsonData = jsonLine ?: return AnimesPage(emptyList(), false)
        val data = json.decodeFromString<PaginationModel>(jsonData).data
        val pagination = data.paginationDorama

        val hasNextPage = pagination?.pageInfo?.hasNextPage ?: false
        val animeList = pagination?.items?.map { animeObject ->
            val urlImg = when {
                !animeObject.posterPath.isNullOrEmpty() -> anime
