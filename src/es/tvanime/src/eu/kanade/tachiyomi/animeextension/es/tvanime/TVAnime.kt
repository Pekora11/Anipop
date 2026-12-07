package eu.kanade.tachiyomi.animeextension.es.tvanime

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.pixeldrainextractor.PixelDrainExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.utils.AnimeHttpLegacySource
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import uy.kohesive.injekt.injectLazy
import java.util.Locale

@Source
abstract class TVAnime :
    AnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val json: Json by injectLazy()
    private val preferences: SharedPreferences by getPreferencesLazy()

    private val mediaHeaders: Headers by lazy {
        headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .set("Origin", baseUrl)
            .build()
    }

    private val episodePageHeaders: Headers by lazy {
        headers.newBuilder()
            .set("X-Requested-With", "XMLHttpRequest")
            .set("Accept", "text/html, */*; q=0.01")
            .set("Referer", "$baseUrl/")
            .build()
    }

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request = GET("$baseUrl/directorio?sort=rating&page=$page", headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseCatalog(response)

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request = GET("$baseUrl/directorio?sort=newest&page=$page", headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseCatalog(response)

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val params = TVAnimeFilters.getSearchParameters(filters)
        val url = "$baseUrl/directorio".toHttpUrl().newBuilder().apply {
            query.takeIf { it.isNotBlank() }?.let { addQueryParameter("q", it) }
            params.type.takeIf { it.isNotBlank() }?.let { addQueryParameter("type", it) }
            params.genre.takeIf { it.isNotBlank() }?.let { addQueryParameter("genre", it) }
            params.status.takeIf { it.isNotBlank() }?.let { addQueryParameter("status", it) }
            params.sort.takeIf { it.isNotBlank() }?.let { addQueryParameter("sort", it) }
            addQueryParameter("page", page.toString())
        }.build()
        return GET(url.toString(), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseCatalog(response)

    private fun parseCatalog(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val currentPage = response.request.url.queryParameter("page")?.toIntOrNull() ?: 1
        val animeList = document.select("article.anime-card").mapNotNull { element ->
            val link = element.selectFirst(".anime-card-title a")
                ?: element.selectFirst("a.anime-card-image")
                ?: return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(link.attr("abs:href"))
                title = element.selectFirst(".anime-card-title")?.text()?.trim().orEmpty()
                thumbnail_url = element.selectFirst("img")?.attr("abs:src")
            }
        }

        val hasNextPage = document.select(".catalog-pagination a[href]").any { anchor ->
            val page = anchor.attr("abs:href").toHttpUrlOrNull()
                ?.queryParameter("page")
                ?.toIntOrNull()
            page != null && page > currentPage
        }

        return AnimesPage(animeList, hasNextPage)
    }

    // =============================== Details ==============================

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.useAsJsoup()
        return SAnime.create().apply {
            title = document.selectFirst(".anime-title")?.text()?.trim().orEmpty()
            description = document.selectFirst(".anime-synopsis")?.text()?.trim()
            genre = document.select(".anime-genres a").joinToString(", ") { it.text().trim() }
            thumbnail_url = document.selectFirst(".anime-poster img")?.attr("abs:src")
            status = when {
                document.selectFirst(".anime-status")?.text()?.contains("emisi", true) == true -> SAnime.ONGOING
                document.selectFirst(".anime-status")?.text()?.contains("finaliz", true) == true -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
        }
    }

    // =============================== Episodes =============================

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.useAsJsoup()
        val animeUrl = response.request.url.toString().substringBefore("?").trimEnd('/')
        val totalPages = document.select("[data-episode-range] option")
            .mapNotNull { it.attr("value").toIntOrNull() }
            .maxOrNull() ?: 1

        val episodes = parseEpisodeCards(document).toMutableList()

        // El sitio solo entrega 50 episodios por página; el resto se carga por AJAX.
        if (totalPages > 1) {
            (2..totalPages).chunked(4).forEach { pages ->
                episodes += pages.parallelCatchingFlatMapBlocking { page ->
                    fetchEpisodePage("$animeUrl/episodes/$page")
                }
            }
        }

        return episodes
            .distinctBy { it.url }
            .sortedBy { it.episode_number }
    }

    private fun fetchEpisodePage(url: String): List<SEpisode> = runCatching {
        client.newCall(GET(url, episodePageHeaders)).execute().use { response ->
            if (response.isSuccessful) parseEpisodeCards(response.useAsJsoup()) else emptyList()
        }
    }.getOrDefault(emptyList())

    private fun parseEpisodeCards(document: Document): List<SEpisode> = document
        .select("a.episode-card[href]")
        .mapIndexedNotNull { index, element ->
            val href = element.attr("abs:href").ifBlank { element.attr("href") }
                .takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
            val number = EPISODE_NUMBER_REGEX.find(href)?.groupValues?.get(1)?.toFloatOrNull()
                ?: (index + 1).toFloat()
            val name = element.selectFirst(".episode-card-body strong")
                ?.text()
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: "Episodio ${number.toInt()}"

            SEpisode.create().apply {
                url = href.removePrefix(baseUrl)
                this.name = name
                episode_number = number
                date_upload = 0L
            }
        }

    // =============================== Videos ===============================

    override suspend fun getVideoList(episode: SEpisode): List<Video> {
        val pageUrl = baseUrl + episode.url
        val document = client.newCall(GET(pageUrl, headers)).awaitSuccess().useAsJsoup()

        val servers = document.select("button.watch-server[data-server-url]")
            .mapNotNull { button ->
                val url = button.attr("data-server-url").trim()
                    .takeIf { it.isNotBlank() } ?: return@mapNotNull null
                ServerLink(
                    url = url,
                    name = button.attr("data-server-name").trim(),
                    language = button.attr("data-server-language").trim().ifBlank { "SUB" },
                    provider = button.attr("data-server-provider").trim(),
                    priority = button.attr("data-server-priority").toIntOrNull() ?: Int.MAX_VALUE,
                )
            }
            .sortedBy { it.priority }
            .distinctBy { it.url }

        if (servers.isEmpty()) return emptyList()

        return servers
            .parallelCatchingFlatMap { link ->
                val label = link.name.ifBlank { link.provider.ifBlank { "Servidor" } }
                val result = try {
                    resolveServer(link)
                } catch (e: Exception) {
                    // DIAGNÓSTICO TEMPORAL: se muestra el motivo del fallo como un "video" más.
                    return@parallelCatchingFlatMap listOf(debugVideo("$label: ${e::class.simpleName} ${e.message.orEmpty().take(70)}"))
                }
                result
            }
            .sortVideos()
    }

    private fun debugVideo(message: String) = Video(videoUrl = "https://tvanime.invalid/debug", videoTitle = "⚠ $message")

    private suspend fun resolveServer(link: ServerLink): List<Video> {
        val prefix = "${link.language.ifBlank { "SUB" }} · "
        val host = link.url.toHttpUrlOrNull()?.host.orEmpty().lowercase(Locale.ROOT)
        val matched = findServer(host) ?: findServer(link.name.lowercase(Locale.ROOT)) ?: findServer(link.provider.lowercase(Locale.ROOT))

        return when (matched) {
            "mega" -> megaExtractor.videosFromUrl(link.url, prefix).map { video ->
                if (preferences.getBoolean(PREF_MEGA_SOFTWARE_DECODING_KEY, true)) {
                    video.copy(mpvArgs = video.mpvArgs.filterNot { it.first == "hwdec" } + ("hwdec" to "no"))
                } else {
                    video
                }
            }
            "hls" -> hlsVideos(link.url, prefix)
            "uns" -> upnShareExtractor.videosFromUrl(link.url, prefix)
            "byse" -> byseVideos(link.url, prefix)
            "voe" -> voeExtractor.videosFromUrl(link.url, prefix)
            "mp4upload" -> mp4uploadVideos(link.url, prefix)
            "streamwish" -> streamWishExtractor.videosFromUrl(link.url) { "$prefix$it" }
            "filelions" -> streamWishExtractor.videosFromUrl(link.url) { "$prefix FileLions:$it" }
            "doodstream" -> doodExtractor.videosFromUrl(link.url, prefix)
            "streamtape" -> streamTapeExtractor.videosFromUrl(link.url, "$prefix StreamTape")
            "vidhide" -> vidHideExtractor.videosFromUrl(link.url) { "$prefix$it" }
            "yourupload" -> yourUploadExtractor.videoFromUrl(link.url, headers = headers, prefix = prefix)
            "pixeldrain" -> pixelDrainExtractor.videosFromUrl(link.url, prefix)
            else -> universalExtractor.videosFromUrl(link.url, headers, prefix = prefix)
        }
    }

    private fun originOf(url: String): String? = url.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" }

    /**
     * Headers de navegador para el HLS de zilla. Los segmentos (/segs/<id>/000.html) están detrás de
     * Cloudflare, que responde 403 si falta `Sec-Fetch-Site: same-origin` (verificado con el log:
     * solo con Referer/UA/Accept -> 403; añadiendo ese header -> 200 y fMP4 real).
     */
    private fun headersFor(referer: String): Headers = headers.newBuilder()
        .set("Referer", referer)
        .set("Accept", "*/*")
        .set("Sec-Fetch-Site", "same-origin")
        .set("Sec-Fetch-Mode", "cors")
        .set("Sec-Fetch-Dest", "empty")
        .build()

    private fun isReachable(url: String, requestHeaders: Headers): Boolean = runCatching {
        client.newCall(GET(url, requestHeaders)).execute().use { it.isSuccessful }
    }.getOrDefault(false)

    private fun hlsVideos(url: String, prefix: String): List<Video> {
        val playlistUrl = url.replace("/play/", "/m3u8/")

        // El .m3u8 es una media playlist (EXT-X-MAP + segmentos .html que en realidad son fMP4).
        // Los mismos headers se usan para el manifest y para cada segmento.
        val candidates = listOf(playlistUrl, url, "$baseUrl/")
            .distinct()
            .map(::headersFor)
        val hlsHeaders = candidates.firstOrNull { isReachable(playlistUrl, it) } ?: candidates.first()

        val videos = runCatching {
            playlistUtils.extractFromHls(
                playlistUrl,
                referer = "", // vacío: así la librería no añade Origin ni cambia nuestro Referer
                masterHeaders = hlsHeaders,
                videoHeaders = hlsHeaders,
                videoNameGen = { quality ->
                    if (quality.equals("Video", true)) "${prefix}HLS" else "$prefix HLS $quality"
                },
            )
        }.getOrDefault(emptyList()).ifEmpty {
            listOf(Video(videoUrl = playlistUrl, videoTitle = "${prefix}HLS", headers = hlsHeaders))
        }

        // Los segmentos se sirven como ".../000.html" (aunque son fMP4). FFmpeg bloquea por
        // seguridad las extensiones que no reconoce como multimedia ("Loading failed"), así que
        // se desactiva esa comprobación para este servidor.
        return videos.map { video ->
            video.copy(
                mpvArgs = video.mpvArgs.filterNot { it.first == "demuxer-lavf-o" } +
                    ("demuxer-lavf-o" to "extension_picky=0,allowed_segment_extensions=ALL,allowed_extensions=ALL"),
            )
        }
    }

    /**
     * The site's MP4Upload embeds no longer ship the `player.src(...)` script the shared
     * extractor looks for, so the direct `<video src="...">` markup is parsed first and the
     * library is kept as a fallback for older embeds.
     */
    private fun mp4uploadVideos(url: String, prefix: String): List<Video> {
        val videoHeaders = headers.newBuilder().set("Referer", "https://mp4upload.com/").build()
        val document = runCatching {
            client.newCall(GET(url, videoHeaders)).execute().useAsJsoup()
        }.getOrNull()

        if (document != null && !document.text().contains("Video removed", true)) {
            val videoUrl = listOf(
                "media-container video[src]",
                "video[src]",
                "video source[src]",
            ).firstNotNullOfOrNull { selector ->
                document.selectFirst(selector)?.attr("abs:src")?.takeIf { it.startsWith("http") }
            }

            if (videoUrl != null) {
                return listOf(
                    Video(
                        videoUrl = videoUrl,
                        videoTitle = "${prefix}MP4Upload",
                        headers = videoHeaders,
                    ),
                )
            }
        }

        return mp4uploadExtractor.videosFromUrl(url, headers, prefix = prefix)
    }

    /** Byse hands out HLS master playlists, which are expanded into per-quality videos. */
    private fun byseVideos(url: String, prefix: String): List<Video> = byseExtractor.videosFromUrl(url, prefix)
        .flatMap { video ->
            if (!video.videoUrl.contains(".m3u8", true)) return@flatMap listOf(video)

            val byseHeaders = video.headers ?: mediaHeaders
            runCatching {
                playlistUtils.extractFromHls(
                    video.videoUrl,
                    referer = byseHeaders["Referer"].orEmpty(),
                    masterHeaders = byseHeaders,
                    videoHeaders = byseHeaders,
                    videoNameGen = { quality ->
                        if (quality.equals("Video", true)) "${prefix}Byse" else "$prefix Byse $quality"
                    },
                )
            }.getOrDefault(emptyList()).ifEmpty { listOf(video) }
        }

    private fun findServer(source: String): String? = when {
        source.isBlank() -> null
        source == "mega" || source.contains("mega.nz") || source.contains("mega.co.nz") -> "mega"
        else -> conventions.firstOrNull { (_, names) ->
            names.any { it in source }
        }?.first
    }

    private val conventions = listOf(
        "hls" to listOf("player.zilla", "zilla-networks"),
        "uns" to listOf("uns.bio", "upnshare"),
        "byse" to listOf("byselapuix", "byse"),
        "streamtape" to listOf("streamtape", "strtape", "shavetape", "streamadblock"),
        "voe" to listOf("voe", "tubelessceliolymph", "simpulumlamerop", "urochsunloath", "nathanfromsubject", "yip.", "metagnathtuggers", "donaldlineelse"),
        "mp4upload" to listOf("mp4upload"),
        "pixeldrain" to listOf("pixeldrain"),
        "streamwish" to listOf("wishembed", "streamwish", "strwish", "wish", "kswplayer", "swhoi", "multimovies", "uqloads", "neko-stream", "swdyu", "iplayerhls", "streamgg"),
        "filelions" to listOf("filelions", "lion", "fviplions"),
        "doodstream" to listOf("doodstream", "dood.", "ds2play", "doods.", "ds2video", "dooood", "d000d", "d0000d"),
        "yourupload" to listOf("yourupload", "yourup"),
        "vidhide" to listOf("ahvsh", "streamhide", "guccihide", "streamvid", "vidhide", "kinoger", "smoothpre", "dhtpre", "peytonepre", "earnvids", "ryderjet"),
    )

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT).orEmpty()
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT).orEmpty()
        val language = preferences.getString(PREF_LANG_KEY, PREF_LANG_DEFAULT).orEmpty()
        return sortedWith(
            compareBy(
                {
                    if (language.isBlank()) {
                        0
                    } else if (it.videoTitle.contains(language, true)) {
                        1
                    } else {
                        0
                    }
                },
                {
                    if (server.isBlank()) {
                        0
                    } else if (it.videoTitle.contains(server, true)) {
                        1
                    } else {
                        0
                    }
                },
                { qualityRank(it.videoTitle, quality) },
            ),
        ).reversed()
    }

    private fun qualityRank(title: String, quality: String): Int {
        val videoQuality = QUALITY_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val preferredQuality = quality.toIntOrNull() ?: 0
        return when {
            videoQuality == preferredQuality && preferredQuality > 0 -> 2
            videoQuality > 0 -> 1
            else -> 0
        }
    }

    private data class ServerLink(
        val url: String,
        val name: String,
        val language: String,
        val provider: String,
        val priority: Int,
    )

    /*---------------------------- Extractors ----------------------------*/
    private val playlistUtils by lazy { PlaylistUtils(client, mediaHeaders) }
    private val megaExtractor by lazy { MegaExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }
    private val pixelDrainExtractor by lazy { PixelDrainExtractor() }
    private val universalExtractor by lazy { UniversalExtractor(client) }
    private val byseExtractor by lazy { ByseExtractor(client, json, baseUrl.toHttpUrl().host) }
    private val upnShareExtractor by lazy { UpnShareExtractor(client, headers, json) }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Servidor preferido",
            summary = "%s",
            entries = SERVER_LIST,
            entryValues = SERVER_LIST,
        )

        screen.addListPreference(
            key = PREF_LANG_KEY,
            default = PREF_LANG_DEFAULT,
            title = "Idioma preferido",
            summary = "%s",
            entries = LANG_ENTRIES,
            entryValues = LANG_VALUES,
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Calidad preferida",
            summary = "%s",
            entries = QUALITY_LIST,
            entryValues = QUALITY_LIST,
        )

        screen.addSwitchPreference(
            key = PREF_MEGA_SOFTWARE_DECODING_KEY,
            default = true,
            title = "Usar decodificación por software en Mega",
            summary = "Evita líneas verdes en el reproductor interno. Desactívalo para usar la configuración de tu reproductor.",
        )
    }

    companion object {
        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "HLS"
        private val SERVER_LIST = listOf(
            "HLS",
            "UPNShare",
            "Mega",
            "Byse",
            "Voe",
            "MP4Upload",
            "StreamWish",
            "VidHide",
            "DoodStream",
            "StreamTape",
            "YourUpload",
            "PixelDrain",
        )

        private const val PREF_LANG_KEY = "preferred_language"
        private const val PREF_LANG_DEFAULT = "SUB"
        private val LANG_ENTRIES = listOf("SUB", "Todos", "DUB")
        private val LANG_VALUES = listOf("SUB", "", "DUB")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = listOf("1080", "720", "480", "360")

        private const val PREF_MEGA_SOFTWARE_DECODING_KEY = "mega_software_decoding"

        private val QUALITY_REGEX = Regex("""(\d+)p""")
        private val EPISODE_NUMBER_REGEX = Regex("""episodio-([0-9]+(?:\.[0-9]+)?)""", RegexOption.IGNORE_CASE)
    }
}
