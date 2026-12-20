package eu.kanade.tachiyomi.animeextension.es.doramasflix

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import android.app.Application
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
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
        headersBuilder()
            .set("accept", "application/graphql-response+json,application/json;q=0.9")
            .set("content-type", "application/json")
            .set("origin", baseUrl)
            .set("referer", "$baseUrl/")
            .set("x-brand-host", host)
            .set("x-forwarded-host", host)
            .build()
    }

    private fun nextActionHeaders(actionId: String, refererPath: String = "/"): Headers = Headers.headersOf(
        "accept", "text/x-component",
        "content-type", "text/plain;charset=UTF-8",
        "next-action", actionId,
        "origin", baseUrl,
        "referer", "$baseUrl$refererPath",
    )

    private fun externalOrInternalImg(url: String?, isThumb: Boolean = false): String = when {
        url.isNullOrBlank() || url == "null" -> ""
        url.startsWith("http") -> url
        isThumb -> "https://image.tmdb.org/t/p/w342$url"
        else -> "https://image.tmdb.org/t/p/w500$url"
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
                var pos = 0
                while (true) {
                    val start = data.indexOf("self.__next_f.push([", pos)
                    if (start == -1) break
                    val quoteStart = data.indexOf('"', start)
                    if (quoteStart == -1) break
                    var i = quoteStart + 1
                    while (i < data.length) {
                        if (data[i] == '\\') {
                            i += 2
                        } else if (data[i] == '"') {
                            break
                        } else {
                            i++
                        }
                    }
                    if (i < data.length) {
                        val rawJsonStr = data.substring(quoteStart, i + 1)
                        val unescaped = runCatching {
                            json.decodeFromString<JsonPrimitive>(rawJsonStr).content
                        }.getOrDefault("")
                        sb.append(unescaped)
                    }
                    pos = i + 1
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
            val overviewIdx = flightData.indexOf("\"overview\":\"")
            if (overviewIdx != -1) {
                val qStart = overviewIdx + 11
                var i = qStart + 1
                while (i < flightData.length) {
                    if (flightData[i] == '\\') i += 2 else if (flightData[i] == '"') break else i++
                }
                if (i < flightData.length) {
                    val overview = runCatching {
                        json.decodeFromString<JsonPrimitive>(flightData.substring(qStart, i + 1)).content
                    }.getOrNull()
                    if (!overview.isNullOrBlank()) anime.description = overview
                }
            }

            if (anime.thumbnail_url.isNullOrBlank() || !anime.thumbnail_url!!.contains("tmdb.org")) {
                val slug = document.location().substringAfterLast("/").substringBefore("?")
                val scopedData = if (slug.isNotBlank() && flightData.contains(slug)) {
                    flightData.substringAfter(slug)
                } else {
                    flightData
                }
                val posterMatch = Regex("\"poster_path\":\"(/[^\"\\\\]+)\"").find(scopedData)
                if (posterMatch != null) {
                    anime.thumbnail_url = externalOrInternalImg(posterMatch.groupValues[1])
                }
            }

            val genres = Regex("\"genres\":\\[(.*?)]").find(flightData)?.groupValues?.get(1)?.let { arr ->
                Regex("\"name\":\"([^\"]+)\"").findAll(arr).map { it.groupValues[1] }.distinct().joinToString()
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
            val payload = "[{\"serie_id\":\"$id\",\"season_number\":1,\"page\":1,\"limit\":100,\"sort\":\"NUMBER_ASC\",\"excludedLabelSlugs\":\"\$undefined\",\"brandHost\":\"$host\"}]"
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
                        name = "T$seasonNum - E$epNum $nameEp"
                        episode_number = epNum.toFloat()
                        date_upload = airDate?.toDate() ?: 0L
                        scanlator = if (isUpcoming) "Próximamente..." else null
                        setUrlWithoutDomain(urlSolverByType("episode", slug))
                    },
                )
            }

            season++
            val nextPayload = "[{\"serie_id\":\"$id\",\"season_number\":$season,\"page\":1,\"limit\":100,\"sort\":\"NUMBER_ASC\",\"excludedLabelSlugs\":\"\$undefined\",\"brandHost\":\"$host\"}]"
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

    private fun buildPaginationDoramaBody(page: Int, isTvShow: Boolean): String =
       "{\"operationName\":\"PaginationDorama\",\"variables\":{\"page\":$page,\"limit\":24,\"filter\":{\"isTVShow\":$isTvShow}}," +
           "\"extensions\":{\"clientLibrary\":{\"name\":\"@apollo/client\",\"version\":\"4.0.7\"}}," +
           "\"query\":\"query PaginationDorama(\$sort: SortDorama, \$limit: Int, \$filter: FilterDoramasInput, \$page: Int, \$excludedLabelSlugs: [String!]) {\\n  " +
           "paginationDorama(sort: \$sort, limit: \$limit, filter: \$filter, page: \$page, excludedLabelSlugs: \$excludedLabelSlugs) {\\n    count\\n    pageInfo {\\n      " +
           "currentPage\\n      perPage\\n      pageCount\\n      itemCount\\n      hasNextPage\\n      hasPreviousPage\\n      __typename\\n    }\\n    items {\\n      " +
           "_id\\n      name\\n      name_es\\n      slug\\n      isTVShow\\n      poster_path\\n      poster\\n      backdrop_path\\n      backdrop\\n      __typename\\n    }\\n    __typename\\n  }\\n}\"}"

    private fun latestRequest(page: Int): Request = POST(
        apiUrl,
        popularRequestHeaders,
        buildPaginationDoramaBody(page, false).toRequestBody("application/json; charset=utf-8".toMediaType()),
    )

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
                !animeObject.posterPath.isNullOrEmpty() -> animeObject.posterPath
                !animeObject.poster.isNullOrEmpty() -> animeObject.poster
                else -> ""
            }

            SAnime.create().apply {
                title = "${animeObject.name} (${animeObject.nameEs})"
                description = animeObject.overview
                genre = animeObject.genres.joinToString { it.name ?: "" }
                thumbnail_url = externalOrInternalImg(urlImg, true)
                setUrlWithoutDomain(urlSolverByType(animeObject.typename, animeObject.slug, animeObject.id))
            }
        }
        return AnimesPage(animeList ?: emptyList(), hasNextPage)
    }

    private fun parseMovieListJson(jsonLine: String?): AnimesPage {
        val jsonData = jsonLine ?: return AnimesPage(emptyList(), false)
        val root = json.decodeFromString<JsonObject>(jsonData)
        val movies = root["data"]?.jsonObject?.get("listMovies")?.jsonArray ?: return AnimesPage(emptyList(), false)

        val animeList = movies.map { elem ->
            val obj = elem.jsonObject
            val id = obj["_id"]?.jsonPrimitive?.content ?: ""
            val slug = obj["slug"]?.jsonPrimitive?.content ?: ""
            val name = obj["name"]?.jsonPrimitive?.content ?: ""
            val nameEs = obj["name_es"]?.jsonPrimitive?.content ?: name
            val posterPath = obj["poster_path"]?.jsonPrimitive?.content
            val poster = obj["poster"]?.jsonPrimitive?.content
            val overview = obj["overview"]?.jsonPrimitive?.content ?: ""
            val urlImg = when {
                !posterPath.isNullOrEmpty() -> posterPath
                !poster.isNullOrEmpty() -> poster
                else -> ""
            }

            SAnime.create().apply {
                title = "$name ($nameEs)"
                description = overview
                thumbnail_url = externalOrInternalImg(urlImg, true)
                setUrlWithoutDomain(urlSolverByType("movie", slug, id))
            }
        }
        return AnimesPage(animeList, false)
    }

    private fun urlSolverByType(type: String, slug: String, id: String? = ""): String = when (type.lowercase()) {
        "dorama", "doramamin" -> "$baseUrl/doramas-online/$slug?id=$id"
        "episode" -> "$baseUrl/episodios/$slug"
        "movie", "moviemin" -> "$baseUrl/peliculas-online/$slug?id=$id"
        else -> ""
    }

    private fun popularRequest(page: Int): Request = POST(
        apiUrl,
        popularRequestHeaders,
        buildPaginationDoramaBody(page, false).toRequestBody("application/json; charset=utf-8".toMediaType()),
    )

    private fun searchParse(response: Response): AnimesPage {
        val responseString = response.body.string()
        return when {
            responseString.startsWith("0:") -> parseSearchRsc(responseString)
            responseString.contains("listMovies") -> parseMovieListJson(responseString)
            else -> parsePopularJson(responseString)
        }
    }

    private fun parseSearchRsc(responseString: String): AnimesPage {
        val root = extractRscJsonPayload(responseString) ?: return AnimesPage(emptyList(), false)
        val dataObj = root["data"]?.jsonObject ?: return AnimesPage(emptyList(), false)
        val animeList = mutableListOf<SAnime>()

        fun mapItems(arrayName: String, typeFallback: String) {
            dataObj[arrayName]?.jsonArray?.forEach { elem ->
                val obj = elem.jsonObject
                val id = obj["_id"]?.jsonPrimitive?.content ?: return@forEach
                val slug = obj["slug"]?.jsonPrimitive?.content ?: return@forEach
                val name = obj["name"]?.jsonPrimitive?.content ?: ""
                val nameEs = obj["name_es"]?.jsonPrimitive?.contentOrNull ?: name
                val posterPath = obj["poster_path"]?.jsonPrimitive?.contentOrNull
                val poster = obj["poster"]?.jsonPrimitive?.contentOrNull
                val typename = obj["__typename"]?.jsonPrimitive?.content ?: typeFallback
                val urlImg = when {
                    !posterPath.isNullOrEmpty() -> posterPath
                    !poster.isNullOrEmpty() -> poster
                    else -> ""
                }

                animeList.add(
                    SAnime.create().apply {
                        title = "$name ($nameEs)"
                        thumbnail_url = externalOrInternalImg(urlImg, true)
                        setUrlWithoutDomain(urlSolverByType(typename, slug, id))
                    },
                )
            }
        }

        mapItems("doramas", "dorama")
        mapItems("movies", "movie")
        return AnimesPage(animeList, false)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.newCall(searchRequest(page, query, filters)).awaitSuccess().use(::searchParse)

    private fun searchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val genreFilter = filterList.find { it is GenreFilter } as GenreFilter

        return when {
            query.isNotBlank() -> searchQueryRequest(query)
            "peliculas" in genreFilter.toUriPart() -> popularMovieRequest(page)
            "variedades" in genreFilter.toUriPart() -> popularVarietiesRequest(page)
            else -> popularRequest(page)
        }
    }

    private fun searchQueryRequest(query: String): Request {
        val fxQuery = query.replace("+", " ").replace("\"", "\\\"")
        val payload = "[{\"q\":\"$fxQuery\",\"limit\":25,\"excludedLabelSlugs\":\"\$undefined\"}]"
        return POST(
            "$baseUrl/",
            nextActionHeaders(ACTION_SEARCH, "/"),
            payload.toRequestBody("text/plain;charset=UTF-8".toMediaType()),
        )
    }

    private fun popularMovieRequest(page: Int): Request {
        val limit = page * 24
        val body = (
            "{\"operationName\":\"listMovies\",\"variables\":{\"limit\":$limit,\"sort\":\"_ID_DESC\"},\"query\":\"query " +
                "listMovies(\$limit: Int, \$sort: SortMovie, \$filter: FilterMoviesInput, \$excludedLabelSlugs: [String!]) {\\n  listMovies(" +
                "limit: \$limit, sort: \$sort, filter: \$filter, excludedLabelSlugs: \$excludedLabelSlugs) {\\n    _id\\n    slug\\n    name\\n    " +
                "name_es\\n    poster_path\\n    poster\\n    overview\\n    __typename\\n  }\\n}\"}"
            ).toRequestBody("application/json; charset=utf-8".toMediaType())

        return POST(apiUrl, popularRequestHeaders, body)
    }

    private fun popularVarietiesRequest(page: Int): Request = POST(
        apiUrl,
        popularRequestHeaders,
        buildPaginationDoramaBody(page, true).toRequestBody("application/json; charset=utf-8".toMediaType()),
    )

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("La busqueda por texto ignora el filtro"),
        GenreFilter(),
    )

    private class GenreFilter :
        UriPartFilter(
            "Géneros",
            arrayOf(
                Pair("Doramas", "doramas"),
                Pair("Películas", "peliculas"),
                Pair("Variedades", "variedades"),
            ),
        )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    private fun String.toDate(): Long = runCatching { DATE_FORMATTER.parse(trim())?.time }.getOrNull() ?: 0L

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = client.newCall(GET("$baseUrl${episode.url}", headers)).awaitSuccess().use(::videosParse).toHosterList()

    private fun videosParse(response: Response): List<Video> {
        val document = response.asJsoup()
        val flightData = extractNextFlightData(document)
        val linksFound = mutableListOf<Pair<String, String>>()

        Regex("\"lang\":\"([^\"]*)\",\"link\":\"(https?:[^\"\\\\]+)\"").findAll(flightData).forEach { match ->
            val langCode = match.groupValues[1]
            val rawUrl = match.groupValues[2].replace("\\/", "/")
            val lang = langCode.getLang().ifEmpty { if (langCode.isNotBlank()) "[$langCode]" else "" }
            linksFound.add(rawUrl to lang)
        }

        Regex("\"link\":\"(https?:[^\"\\\\]+)\"").findAll(flightData).forEach { match ->
            val rawUrl = match.groupValues[1].replace("\\/", "/")
            if (linksFound.none { it.first == rawUrl }) {
                linksFound.add(rawUrl to "")
            }
        }

        document.select("iframe[src]").forEach { iframe ->
            val src = iframe.absUrl("src").ifEmpty { iframe.attr("src") }
            if (src.startsWith("http")) {
                linksFound.add(src to "")
            }
        }

        return linksFound.distinctBy { it.first }
            .parallelCatchingFlatMapBlocking { (link, lang) ->
                val (finalLink, serverId) = getRealLink(link)
                serverVideoResolver(finalLink, lang, serverId)
            }
    }

    private suspend fun getRealLink(link: String): Pair<String, String> {
        if (link.contains("embedshortener.co/e/")) {
            return runCatching {
                val token = link.substringAfter("embedshortener.co/e/").substringBefore("?")
                val parts = token.split(".")
                if (parts.size < 2) return link to ""
                val payloadJson = String(Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP))
                val obj = json.parseToJsonElement(payloadJson).jsonObject
                val encodedLink = obj["link"]?.jsonPrimitive?.contentOrNull ?: return link to ""
                val serverId = obj["server"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val decodedUrl = String(Base64.decode(encodedLink, Base64.DEFAULT))
                decodedUrl to serverId
            }.getOrDefault(link to "")
        }

        if (!link.contains("fkplayer.xyz")) return link to ""

        val token = client.newCall(GET(link)).awaitSuccess().useAsJsoup()
            .selectFirst("script:containsData({\"props\":{\"pageProps\":{)")?.data()
            ?.parseAs<TokenModel>()

        val requestBody = "{\"token\":\"${token?.props?.pageProps?.token ?: token?.query?.token}\"}".toJsonRequestBody()

        val headersVideo = headers.newBuilder()
            .add("origin", "https://${link.toHttpUrl().host}")
            .add("Content-Type", "application/json")
            .build()

        val json = client.newCall(POST("https://fkplayer.xyz/api/decoding", headersVideo, requestBody))
            .awaitSuccess().parseAs<VideoToken>()

        return String(Base64.decode(json.link, Base64.DEFAULT)) to ""
    }

    private suspend fun serverVideoResolver(url: String, prefix: String = "", serverId: String = ""): List<Video> {
        val embedUrl = url.lowercase()
        return when {
            serverId == "4721" || "primeload" in embedUrl ->
                extractPrimeload(url, prefix)

            serverId == "1230" || "voe" in embedUrl ->
                VoeExtractor(client, headers).videosFromUrl(url, " $prefix")

            "ok.ru" in embedUrl || "okru" in embedUrl ->
                OkruExtractor(client).videosFromUrl(url, prefix = "$prefix ")

            serverId == "958695" || "filemoon" in embedUrl || "moonplayer" in embedUrl || "byse" in embedUrl -> {
                val vidHeaders = headers.newBuilder()
                    .add("Origin", "https://${url.toHttpUrl().host}")
                    .add("Referer", "https://${url.toHttpUrl().host}/")
                    .build()
                FilemoonExtractor(client).videosFromUrl(url, prefix = "$prefix Filemoon:", headers = vidHeaders)
            }

            "uqload" in embedUrl -> UqloadExtractor(client).videosFromUrl(url, prefix = prefix)

            "mp4upload" in embedUrl -> Mp4uploadExtractor(client).videosFromUrl(url, prefix = "$prefix ", headers = headers)

            serverId == "7286" || "doodstream" in embedUrl || "dood." in embedUrl || "d000d" in embedUrl || "ds2play" in embedUrl || "do7go" in embedUrl ->
                listOfNotNull(DoodExtractor(client).videoFromUrl(url.replace("https://doodstream.com/e/", "https://dood.to/e/"), "$prefix DoodStream"))

            "streamlare" in embedUrl -> StreamlareExtractor(client).videosFromUrl(url, prefix = prefix)

            "yourupload" in embedUrl || "upload" in embedUrl -> YourUploadExtractor(client).videoFromUrl(url, headers = headers, prefix = "$prefix ")

            serverId == "38585" || "wishembed" in embedUrl || "streamwish" in embedUrl || "strwish" in embedUrl || "wish" in embedUrl || "ghbrisk" in embedUrl || "hglink" in embedUrl -> {
                val docHeaders = headers.newBuilder()
                    .add("Origin", "https://${url.toHttpUrl().host}")
                    .add("Referer", "https://${url.toHttpUrl().host}/")
                    .build()
                StreamWishExtractor(client, docHeaders).videosFromUrl(url, videoNameGen = { "$prefix StreamWish:$it" })
            }

            "burstcloud" in embedUrl || "burst" in embedUrl -> BurstCloudExtractor(client).videoFromUrl(url, headers = headers, prefix = "$prefix ")

            "fastream" in embedUrl -> FastreamExtractor(client, headers).videosFromUrl(url, prefix = "$prefix Fastream:")

            "upstream" in embedUrl -> UpstreamExtractor(client).videosFromUrl(url, prefix = "$prefix ")

            serverId == "8309" || "streamtape" in embedUrl || "stp" in embedUrl || "stape" in embedUrl ->
                listOfNotNull(StreamTapeExtractor(client).videoFromUrl(url, quality = "$prefix StreamTape"))

            "ahvsh" in embedUrl || "streamhide" in embedUrl -> VidHideExtractor(client, headers).videosFromUrl(url, videoNameGen = { "$prefix StreamHide:$it" })

            "filelions" in embedUrl || "lion" in embedUrl -> StreamWishExtractor(client, headers).videosFromUrl(url, videoNameGen = { "$prefix FileLions:$it" })

            "vudeo" in embedUrl || "vudea" in embedUrl -> VudeoExtractor(client).videosFromUrl(url, "$prefix ")

            else -> emptyList()
        }
    }

    private fun extractPrimeload(url: String, prefix: String): List<Video> {
        val latch = CountDownLatch(1)
        var videoUrl: String? = null
        val handler = Handler(Looper.getMainLooper())
        var webView: WebView? = null

        handler.post {
            webView = WebView(Injekt.get<Application>()).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                headers["User-Agent"]?.let { settings.userAgentString = it }

                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): WebResourceResponse? {
                        val reqUrl = request?.url?.toString().orEmpty()
                        if ((reqUrl.contains(".m3u8") || reqUrl.contains(".mpd")) && !reqUrl.contains("thumbnails")) {
                            videoUrl = reqUrl
                            latch.countDown()
                        }
                        return super.shouldInterceptRequest(view, request)
                    }
                }

                loadUrl(url, mapOf("Referer" to "https://embedshortener.co/"))
            }
        }

        latch.await(15, TimeUnit.SECONDS)

        handler.post {
            webView?.stopLoading()
            webView?.destroy()
            webView = null
        }

        val finalUrl = videoUrl ?: return emptyList()
        val videoHeaders = headers.newBuilder()
            .set("Origin", "https://primeload.co")
            .set("Referer", "https://primeload.co/")
            .build()

        return listOf(Video(finalUrl, "$prefix Primeload".trim(), finalUrl, videoHeaders))
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        val lang = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        return this.sortedWith(
            compareBy(
                { it.videoTitle.contains(lang) },
                { it.videoTitle.contains(server, true) },
                { it.videoTitle.contains(quality) },
                { Regex("""(\d+)p""").find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_LANGUAGE_KEY
            title = "Preferred language"
            entries = LANGUAGE_LIST
            entryValues = LANGUAGE_LIST
            setDefaultValue(PREF_LANGUAGE_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)
    }
}
