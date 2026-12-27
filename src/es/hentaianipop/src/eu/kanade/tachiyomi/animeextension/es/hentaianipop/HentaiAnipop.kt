package eu.kanade.tachiyomi.animeextension.es.hentaianipop

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import java.util.Locale

@Source
abstract class HentaiAnipop :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences: SharedPreferences by getPreferencesLazy()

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

    private val voe by lazy { VoeExtractor(client, headers) }
    private val streamWish by lazy { StreamWishExtractor(client, headers) }
    private val vidHide by lazy { VidHideExtractor(client, headers) }
    private val mp4upload by lazy { Mp4uploadExtractor(client) }
    private val yourUpload by lazy { YourUploadExtractor(client) }
    private val mega by lazy { MegaExtractor(client, headers) }
    private val universal by lazy { UniversalExtractor(client) }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4)

    override fun headersBuilder() = super.headersBuilder()
        .set("Accept-Language", "es-ES,es;q=0.9")

    // ============================== Catálogo ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchCatalogue("$baseUrl/catalogo", page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchCatalogue("$baseUrl/catalogo", page)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Filtrar catálogo"),
        GenreFilter(),
    )

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val builder = "$baseUrl/catalogo".toHttpUrl().newBuilder()
        query.trim().takeIf(String::isNotBlank)?.let { builder.addQueryParameter("search", it) }
        filters.filterIsInstance<GenreFilter>().firstOrNull()?.selectedSlug()?.let {
            builder.addQueryParameter("genre", it)
        }
        if (page > 1) builder.addQueryParameter("page", page.toString())
        return parseCatalogue(builder.build().toString(), page)
    }

    private suspend fun fetchCatalogue(path: String, page: Int): AnimesPage {
        val url = "$path".toHttpUrl().newBuilder()
            .apply { if (page > 1) addQueryParameter("page", page.toString()) }
            .build()
        return parseCatalogue(url.toString(), page)
    }

    private suspend fun parseCatalogue(url: String, page: Int): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = parseCards(document)
        val hasNextPage = document.selectFirst("a[href*='page=${page + 1}']") != null
        return AnimesPage(animes, hasNextPage && animes.isNotEmpty())
    }

    private fun parseCards(document: Document): List<SAnime> = document.select("article").mapNotNull { article ->
        val anchor = article.selectFirst("a[href^=/media/]") ?: return@mapNotNull null
        val href = anchor.absUrl("href").takeIf { it.startsWith(baseUrl) } ?: return@mapNotNull null
        val path = href.removePrefix(baseUrl).substringBefore("?").substringBefore("#")
        if (!MEDIA_PATH_REGEX.matches(path)) return@mapNotNull null

        val title = article.selectFirst("h3")?.text()?.trim().orEmpty()
            .ifBlank { anchor.selectFirst("span.sr-only")?.text()?.removePrefix("Ver ")?.trim().orEmpty() }
            .ifBlank { article.selectFirst("img")?.attr("alt")?.removePrefix("Portada de ")?.trim().orEmpty() }
        if (title.isBlank()) return@mapNotNull null

        SAnime.create().apply {
            this.title = title
            url = path
            thumbnail_url = article.selectFirst("img")?.let { img ->
                img.absUrl("src").ifBlank { img.absUrl("data-src") }
            }?.takeIf { it.startsWith("http") }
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

        val path = anime.url.substringBefore("#")
        val document = client.get(baseUrl + path).useAsJsoup()

        val updatedAnime = if (fetchDetails) {
            anime.apply {
                document.selectFirst("h1")?.text()?.trim()?.takeIf(String::isNotEmpty)?.let { title = it }
                document.selectFirst("meta[property=og:image]")?.attr("content")
                    ?.takeIf { it.startsWith("http") }?.let { thumbnail_url = it }
                document.selectFirst(".entry")?.text()?.trim()?.takeIf(String::isNotEmpty)
                    ?.let { description = it }
                genre = document.select("a[href*='genre=']").map { it.text().trim() }
                    .filter(String::isNotBlank).distinct().joinToString(", ")
                    .takeIf(String::isNotBlank) ?: genre
                status = if (document.text().contains("Finalizado", ignoreCase = true)) {
                    SAnime.COMPLETED
                } else {
                    SAnime.ONGOING
                }
            }
        } else {
            anime
        }

        val episodeList = if (fetchEpisodes) {
            document.select("a[href^=/media/]")
                .mapNotNull { link ->
                    val href = link.absUrl("href").takeIf { it.startsWith(baseUrl) } ?: return@mapNotNull null
                    val episodePath = href.removePrefix(baseUrl).substringBefore("?").substringBefore("#")
                    val number = EPISODE_PATH_REGEX.find(episodePath)?.groupValues?.getOrNull(1) ?: return@mapNotNull null
                    SEpisode.create().apply {
                        this.url = episodePath
                        name = "Episodio $number"
                        episode_number = number.toFloatOrNull() ?: 0f
                    }
                }
                .distinctBy(SEpisode::url)
                .sortedBy(SEpisode::episode_number)
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, episodeList)
    }

    // ============================== Servidores y vídeos ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val pageUrl = baseUrl + episode.url
        val document = client.get(pageUrl).useAsJsoup()
        val data = document.select("script").firstNotNullOfOrNull { script ->
            script.data().takeIf { it.contains("embeds:") }
        }

        val hosters = mutableListOf<Hoster>()
        if (data != null) {
            val embedsBlock = data.substringAfter("embeds:")
                .substringBefore("downloads:")
                .substringBefore("uses:{params")
            EMBED_LANG_REGEX.findAll(embedsBlock).forEach { langMatch ->
                val lang = langMatch.groupValues[1]
                val chunk = langMatch.groupValues[2]
                EMBED_PAIR_REGEX.findAll(chunk).forEach { match ->
                    val server = match.groupValues[1].trim()
                    val url = match.groupValues[2].trim()
                    if (url.startsWith("http")) {
                        hosters += Hoster(
                            hosterUrl = url,
                            hosterName = "${langPrefix(lang)}$server",
                            internalData = pageUrl,
                        )
                    }
                }
            }
        }

        if (hosters.isEmpty()) {
            document.selectFirst("iframe[src]")?.absUrl("src")
                ?.takeIf { it.startsWith("http") }
                ?.let { url ->
                    hosters += Hoster(hosterUrl = url, hosterName = "Servidor", internalData = pageUrl)
                }
        }

        val uniqueHosters = hosters.distinctBy(Hoster::hosterUrl)
        val preferred = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_AUTO).orEmpty()
        if (preferred.isBlank()) return uniqueHosters

        return uniqueHosters.sortedBy { hoster ->
            if (hosterMatches(hoster, preferred)) 0 else 1
        }
    }

    private fun hosterMatches(hoster: Hoster, preferred: String): Boolean {
        val host = hoster.hosterUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
        val name = hoster.hosterName.lowercase(Locale.ROOT)
        val aliases = SERVER_ALIASES[preferred].orEmpty()
        return aliases.any { alias -> host.contains(alias) || name.contains(alias) }
    }

    private fun langPrefix(lang: String): String = when (lang) {
        "SUB", "LAT" -> "$lang · "
        else -> ""
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        if (!url.startsWith("http")) return emptyList()

        val host = url.toHttpUrl().host.lowercase()
        val referer = hoster.internalData.ifBlank { "$baseUrl/" }
        val prefix = hoster.hosterName
        val streamHeaders = headers.newBuilder().set("Referer", referer).build()

        return runCatching {
            when {
                host.contains("dotanborito") -> dotanboritoVideos(url, prefix)

                url.contains(".m3u8", ignoreCase = true) ->
                    hlsVideos(url, referer, streamHeaders, prefix)

                url.contains(".mp4", ignoreCase = true) ->
                    listOf(Video(videoUrl = url, videoTitle = prefix, headers = streamHeaders))

                host.contains("voe") ->
                    voe.videosFromUrl(url, "$prefix · ")

                host.contains("yourupload") ->
                    yourUpload.videoFromUrl(url, headers, prefix = prefix)

                host.contains("streamwish") || host.contains("wishembed") ||
                    host.contains("strwish") || host.contains("ghbrisk") ||
                    host.contains("filelions") ->
                    streamWish.videosFromUrl(url) { "$prefix · $it" }

                host.contains("vidhide") || host.contains("streamhide") ||
                    host.contains("ahvsh") || host.contains("guccihide") ||
                    host.contains("ryderjet") ->
                    vidHide.videosFromUrl(url) { "$prefix · $it" }

                host.contains("mp4upload") ->
                    mp4upload.videosFromUrl(url, headers, prefix)

                host.contains("mega.nz") || host.contains("mega.co.nz") ->
                    mega.videosFromUrl(url, prefix)

                else -> universal.videosFromUrl(url, streamHeaders, prefix = prefix)
            }
        }.getOrElse { emptyList() }
    }

    private fun dotanboritoVideos(url: String, prefix: String): List<Video> {
        val id = url.toHttpUrl().pathSegments.lastOrNull { it.isNotBlank() } ?: return emptyList()
        val m3u8Url = "https://cdn.dotanborito.net/m3u8/$id"
        val headers = headers.newBuilder().set("Referer", "https://cdn.dotanborito.net/").build()
        return listOf(Video(videoUrl = m3u8Url, videoTitle = prefix, headers = headers))
    }

    private fun hlsVideos(url: String, referer: String, streamHeaders: okhttp3.Headers, prefix: String): List<Video> {
        val extracted = runCatching {
            playlistUtils.extractFromHls(
                playlistUrl = url,
                referer = referer,
                masterHeaders = streamHeaders,
                videoHeaders = streamHeaders,
                videoNameGen = { quality -> if (quality.isBlank()) prefix else "$prefix · $quality" },
            )
        }.getOrNull().orEmpty()
        if (extracted.isNotEmpty()) return extracted
        return listOf(Video(videoUrl = url, videoTitle = prefix, headers = streamHeaders))
    }

    private fun AnimeFilter.Select<String>.selectedSlug(): String? = GENRES.getOrNull(state)?.second

    private companion object {
        const val PREF_SERVER_KEY = "preferred_server"
        const val PREF_SERVER_AUTO = ""

        val SERVER_NAMES = arrayOf(
            "Automático (orden del sitio)",
            "Dotanborito",
            "Voe",
            "StreamWish",
            "VidHide",
            "Mp4Upload",
            "YourUpload",
            "Mega",
        )
        val SERVER_VALUES = arrayOf(
            PREF_SERVER_AUTO,
            "dotanborito",
            "voe",
            "streamwish",
            "vidhide",
            "mp4upload",
            "yourupload",
            "mega",
        )
        val SERVER_ALIASES = mapOf(
            "dotanborito" to listOf("dotanborito"),
            "voe" to listOf("voe"),
            "streamwish" to listOf("streamwish", "wishembed", "strwish", "ghbrisk", "filelions"),
            "vidhide" to listOf("vidhide", "streamhide", "ahvsh", "guccihide", "ryderjet"),
            "mp4upload" to listOf("mp4upload"),
            "yourupload" to listOf("yourupload"),
            "mega" to listOf("mega.nz", "mega.co.nz", "mega"),
        )

        val GENRES = listOf(
            "Todos" to "",
            "3D" to "3d",
            "Ahegao" to "ahegao",
            "Anal" to "anal",
            "Casadas" to "casadas",
            "Chikan" to "chikan",
            "Ecchi" to "ecchi",
            "Elfas" to "elfas",
            "Enfermeras" to "enfermeras",
            "Escolares" to "escolares",
            "Gal" to "gal",
            "Hardcore" to "hardcore",
            "Harem" to "harem",
            "Incesto" to "incesto",
            "Juegos sexuales" to "juegos-sexuales",
            "Maids" to "maids",
            "Milfs" to "milfs",
            "Netorare" to "netorare",
            "Ninfomanía" to "ninfomania",
            "Orgías" to "orgias",
            "Oyakodon" to "oyakodon",
            "Paizuri" to "paizuri",
            "Petit" to "petit",
            "Romance" to "romance",
            "Shota" to "shota",
            "Succubus" to "succubus",
            "Tetonas" to "tetonas",
            "Threesome" to "threesome",
            "Vanilla" to "vanilla",
            "Violación" to "violacion",
            "Vírgenes" to "virgenes",
            "Yuri" to "yuri",
        )
        val MEDIA_PATH_REGEX = Regex("""^/media/[^/]+/?$""")
        val EPISODE_PATH_REGEX = Regex("""^/media/[^/]+/(\d+(?:\.\d+)?)/?$""")
        val EMBED_LANG_REGEX = Regex("""([A-Z]+):\[(.*?)\](?=,|\})""", RegexOption.DOT_MATCHES_ALL)
        val EMBED_PAIR_REGEX = Regex("""\{server:"([^"]+)",url:"([^"]+)"\}""")
    }

    private inner class GenreFilter :
        AnimeFilter.Select<String>(
            "Género",
            GENRES.map { it.first }.toTypedArray(),
        )
}
