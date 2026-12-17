package eu.kanade.tachiyomi.animeextension.es.pelisgoanipop

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.extractNextJs
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import uy.kohesive.injekt.injectLazy
import java.util.Locale

@Source
abstract class PelisGO :
    AniSource(),
    ConfigurableAnimeSource {

    private val preferences: SharedPreferences by getPreferencesLazy()

    private val json: Json by injectLazy()

    private val okru by lazy { OkruExtractor(client, headers) }
    private val dood by lazy { DoodExtractor(client) }
    private val voe by lazy { VoeExtractor(client, headers) }
    private val filemoon by lazy { FilemoonExtractor(client) }
    private val streamWish by lazy { StreamWishExtractor(client, headers) }
    private val vidHide by lazy { VidHideExtractor(client, headers) }
    private val lulu by lazy { LuluExtractor(client, headers) }
    private val universal by lazy { UniversalExtractor(client) }
    private val playlistUtils by lazy { PlaylistUtils(client) }

    @Volatile
    private var sessionToken: String? = null

    @Volatile
    private var sessionExpires: Long = 0L

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4)

    override fun headersBuilder() = super.headersBuilder()
        .set("Accept-Language", "es-ES,es;q=0.9")
        .set("Referer", "$baseUrl/")

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_AUTO,
            title = "Servidor preferido",
            summary = "%s",
            entries = SERVER_NAMES,
            entryValues = SERVER_VALUES,
        )
    }

    // ============================== Catálogo ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchCatalogue("$baseUrl/movies${pageQuery(page)}", page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchCatalogue("$baseUrl/series${pageQuery(page)}", page)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList()

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val search = query.trim()
        if (search.isEmpty()) return getPopularAnime(page)
        // El buscador devuelve todas las coincidencias en una sola página.
        if (page > 1) return AnimesPage(emptyList(), false)

        val url = "$baseUrl/search".toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("q", search)
            ?.build()
            ?.toString()
            ?: return AnimesPage(emptyList(), false)

        val document = client.get(url).useAsJsoup()
        return AnimesPage(parseCards(document), false)
    }

    private fun pageQuery(page: Int): String = if (page <= 1) "" else "?page=$page"

    private suspend fun fetchCatalogue(url: String, page: Int): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = parseCards(document)
        val totalPages = TOTAL_PAGES_REGEX.find(document.html())?.groupValues?.get(1)?.toIntOrNull() ?: 1
        return AnimesPage(animes, page < totalPages && animes.isNotEmpty())
    }

    private fun parseCards(document: org.jsoup.nodes.Document): List<SAnime> = document.select("a[href]").mapNotNull { anchor ->
        val href = anchor.absUrl("href").takeIf { it.startsWith(baseUrl) } ?: return@mapNotNull null
        val path = href.removePrefix(baseUrl).substringBefore("?").substringBefore("#")
        if (!PATH_REGEX.matches(path)) return@mapNotNull null

        val image = anchor.selectFirst("img")
        val title = image?.attr("alt")?.trim().orEmpty()
            .ifBlank { anchor.selectFirst("h3, h2")?.text()?.trim().orEmpty() }
        if (title.isBlank()) return@mapNotNull null

        SAnime.create().apply {
            this.title = title
            url = path
            thumbnail_url = image?.let { it.absUrl("src").ifBlank { it.attr("src") } }
                ?.takeIf { it.startsWith("http") }
        }
    }.distinctBy(SAnime::url)

    // ============================== Detalle y episodios ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val animePath = anime.url.substringBefore("#")
        val isMovie = animePath.startsWith("/movies/")
        val document = client.get(baseUrl + animePath).useAsJsoup()

        val updatedAnime = if (fetchDetails) {
            val data = parseJsonLd(document)
            anime.apply {
                data?.str("name")?.let { title = it }
                data?.str("description")?.trim()?.takeIf(String::isNotBlank)?.let { description = it }
                data?.str("image")?.takeIf(String::isNotBlank)?.let { thumbnail_url = it }
                (data?.get("genre") as? JsonArray)?.let { genres ->
                    genre = genres.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                        .filter(String::isNotBlank)
                        .joinToString(", ")
                        .takeIf(String::isNotBlank)
                }
                status = if (isMovie) SAnime.COMPLETED else SAnime.ONGOING
            }
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) {
            if (isMovie) {
                listOf(
                    SEpisode.create().apply {
                        name = "Película"
                        episode_number = 1f
                        url = animePath
                        date_upload = 0L
                    },
                )
            } else {
                parseEpisodes(document, animePath)
            }
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun parseJsonLd(document: org.jsoup.nodes.Document): JsonObject? = document.select("script[type=application/ld+json]").firstNotNullOfOrNull { script ->
        runCatching { json.parseToJsonElement(script.data()) as? JsonObject }.getOrNull()
    }

    private fun parseEpisodes(document: org.jsoup.nodes.Document, animePath: String): List<SEpisode> {
        val payload = document.extractNextJs<JsonElement> { element ->
            element is JsonObject && "seasons" in element && "serieId" in element
        } as? JsonObject
        val seasons = payload?.get("seasons") as? JsonArray ?: return emptyList()

        val episodes = mutableListOf<SEpisode>()
        var counter = 0

        seasons.mapNotNull { it as? JsonObject }
            .sortedBy { it.int("number") ?: Int.MAX_VALUE }
            .forEach { season ->
                val seasonNumber = season.int("number") ?: 1
                val seasonEpisodes = season["episodes"] as? JsonArray ?: return@forEach

                seasonEpisodes.mapNotNull { it as? JsonObject }
                    .sortedBy { it.int("number") ?: Int.MAX_VALUE }
                    .forEach { episode ->
                        val id = episode.str("id") ?: return@forEach
                        val number = episode.int("number") ?: 0
                        val title = episode.str("title").orEmpty()
                        counter++

                        episodes += SEpisode.create().apply {
                            url = "$animePath#episode=$id"
                            name = buildString {
                                append("T${seasonNumber}E$number")
                                if (title.isNotBlank()) append(" - $title")
                            }
                            episode_number = counter.toFloat()
                            date_upload = 0L
                        }
                    }
            }

        return episodes.distinctBy(SEpisode::url)
    }

    // ============================== Servidores y vídeos ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val pagePath = episode.url.substringBefore("#")
        val pageUrl = baseUrl + pagePath

        val streamUrl = if (episode.url.contains("#episode=")) {
            val episodeId = episode.url.substringAfter("#episode=").substringBefore("&")
            if (episodeId.isBlank()) return emptyList()
            "$baseUrl/api/series/episode/$episodeId/stream"
        } else {
            val movieId = fetchMovieId(pageUrl) ?: return emptyList()
            "$baseUrl/api/movies/$movieId/stream"
        }

        val response = requestStream(streamUrl, pageUrl) ?: return emptyList()
        val links = response["links"] as? JsonArray ?: return emptyList()

        val hosters = links.mapNotNull { element ->
            val link = element as? JsonObject ?: return@mapNotNull null
            val url = link.str("url")?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            if (link.bool("locked") == true) return@mapNotNull null

            val server = link.str("server") ?: link.str("name") ?: "Servidor"
            val language = link.str("language")
            val quality = link.str("quality")
            val hosterName = listOfNotNull(language, server, quality)
                .joinToString(" - ")
                .ifBlank { "Servidor" }

            Hoster(
                hosterUrl = url,
                hosterName = hosterName,
                internalData = pageUrl,
            )
        }.distinctBy(Hoster::hosterUrl)

        val preferred = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_AUTO).orEmpty()
        if (preferred.isBlank()) return hosters
        return hosters.sortedBy { hoster ->
            if (hosterMatches(hoster, preferred)) 0 else 1
        }
    }

    private fun hosterMatches(hoster: Hoster, preferred: String): Boolean {
        val host = hoster.hosterUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
        val name = hoster.hosterName.lowercase(Locale.ROOT)
        val aliases = SERVER_ALIASES[preferred].orEmpty()
        return aliases.any { alias -> host.contains(alias) || name.contains(alias) }
    }

    private suspend fun fetchMovieId(pageUrl: String): String? {
        val document = client.get(pageUrl).useAsJsoup()
        val payload = document.extractNextJs<JsonElement> { element ->
            element is JsonObject && "movieId" in element
        } as? JsonObject
        return payload?.str("movieId")
    }

    private suspend fun requestStream(streamUrl: String, pageUrl: String, retry: Boolean = true): JsonObject? {
        val token = getSessionToken()
        val requestHeaders = headers.newBuilder()
            .set("Accept", "application/json, text/plain, */*")
            .set("Referer", pageUrl)
            .set("Origin", baseUrl)
            .apply { if (!token.isNullOrBlank()) set("x-session-id", token) }
            .build()

        val response = client.get(streamUrl, requestHeaders, ensureSuccess = false)
        val code = response.code
        val body = response.use { it.body.string() }

        if (code == 403 && retry) {
            getSessionToken(force = true)
            return requestStream(streamUrl, pageUrl, retry = false)
        }
        if (code !in 200..299) return null

        return runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
    }

    private suspend fun getSessionToken(force: Boolean = false): String? {
        val now = System.currentTimeMillis()
        if (!force) {
            val cached = sessionToken
            if (!cached.isNullOrBlank() && now < sessionExpires) return cached
        }

        val requestHeaders = headers.newBuilder()
            .set("Accept", "application/json")
            .set("Content-Type", "application/json")
            .set("Origin", baseUrl)
            .set("Referer", "$baseUrl/")
            .build()

        val response = runCatching {
            client.post(
                url = "$baseUrl/api/session/sync",
                headers = requestHeaders,
                body = "{}".toRequestBody(JSON_MEDIA_TYPE),
                ensureSuccess = false,
            )
        }.getOrNull() ?: return null

        val code = response.code
        val body = response.use { it.body.string() }
        if (code !in 200..299) return null

        val sid = runCatching {
            (json.parseToJsonElement(body) as? JsonObject)?.str("sid")
        }.getOrNull()

        if (!sid.isNullOrBlank()) {
            sessionToken = sid
            sessionExpires = now + SESSION_TTL_MS
        }
        return sid
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        if (!url.startsWith("http")) return emptyList()

        val host = url.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
        val referer = hoster.internalData.ifBlank { "$baseUrl/" }
        val prefix = hoster.hosterName
        val streamHeaders = headers.newBuilder().set("Referer", referer).build()

        return runCatching {
            when {
                url.contains(".m3u8", ignoreCase = true) ->
                    hlsVideos(url, referer, streamHeaders, prefix)

                url.contains(".mp4", ignoreCase = true) ->
                    listOf(Video(videoUrl = url, videoTitle = prefix, headers = streamHeaders))

                host.contains("ok.ru") || host.contains("okru") ->
                    okru.videosFromUrl(url, "$prefix - ")

                host.contains("playmogo") || host.contains("dood") ||
                    host.contains("ds2play") || host.contains("dsvplay") ->
                    dood.videosFromUrl(url, prefix)

                host.contains("voe") ->
                    voe.videosFromUrl(url, "$prefix - ")

                host.contains("filemoon") || host.contains("fviplions") ->
                    filemoon.videosFromUrl(url, "$prefix - ", streamHeaders, referer)

                host.contains("lulu") ->
                    lulu.videosFromUrl(url, prefix)

                host.contains("streamwish") || host.contains("wishembed") ||
                    host.contains("strwish") || host.contains("filelions") ->
                    streamWish.videosFromUrl(url) { "$prefix - $it" }

                host.contains("vidhide") || host.contains("streamhide") ||
                    host.contains("ahvsh") || host.contains("guccihide") ->
                    vidHide.videosFromUrl(url) { "$prefix - $it" }

                else -> universal.videosFromUrl(url, streamHeaders, prefix = prefix)
            }
        }.getOrElse { emptyList() }
    }

    private fun hlsVideos(url: String, referer: String, streamHeaders: okhttp3.Headers, prefix: String): List<Video> {
        val extracted = runCatching {
            playlistUtils.extractFromHls(
                playlistUrl = url,
                referer = referer,
                masterHeaders = streamHeaders,
                videoHeaders = streamHeaders,
                videoNameGen = { quality -> if (quality.isBlank()) prefix else "$prefix - $quality" },
            )
        }.getOrNull().orEmpty()

        if (extracted.isNotEmpty()) return extracted
        return listOf(Video(videoUrl = url, videoTitle = prefix, headers = streamHeaders))
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

    private companion object {
        const val SESSION_TTL_MS = 600_000L
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
        val PATH_REGEX = Regex("""^/(movies|series)/[^/]+/?$""")
        val TOTAL_PAGES_REGEX = Regex("""totalPages\D{0,10}(\d+)""")

        const val PREF_SERVER_KEY = "preferred_server"
        const val PREF_SERVER_AUTO = ""

        val SERVER_NAMES = listOf(
            "Automático (orden del sitio)",
            "Ok.ru",
            "Doodstream",
            "Voe",
            "Filemoon",
            "Lulu",
            "StreamWish",
            "VidHide",
        )
        val SERVER_VALUES = listOf(
            PREF_SERVER_AUTO,
            "okru",
            "dood",
            "voe",
            "filemoon",
            "lulu",
            "streamwish",
            "vidhide",
        )
        val SERVER_ALIASES = mapOf(
            "okru" to listOf("ok.ru", "okru"),
            "dood" to listOf("playmogo", "dood", "ds2play", "dsvplay"),
            "voe" to listOf("voe"),
            "filemoon" to listOf("filemoon", "fviplions"),
            "lulu" to listOf("lulu"),
            "streamwish" to listOf("streamwish", "wishembed", "strwish", "filelions"),
            "vidhide" to listOf("vidhide", "streamhide", "ahvsh", "guccihide"),
        )
    }
}
