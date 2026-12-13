package eu.kanade.tachiyomi.animeextension.es.doramaexpressanipop

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.lib.autoUnpacker
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

@Source
abstract class DoramaExpress :
    AniSource(),
    ConfigurableAnimeSource {

    private val preferences: SharedPreferences by getPreferencesLazy()

    // El sitio devuelve una página 503 con un reto JS que fija la cookie ypg_chal.
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(ChallengeInterceptor(baseUrl.toHttpUrl().host))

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

    override val supportsLatest = true

    override fun headersBuilder() = super.headersBuilder()
        .set("Accept-Language", "es-ES,es;q=0.9")
        .set("Referer", "$baseUrl/")

    // ============================== Catálogo ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchCatalogue(popularUrl(page), page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchCatalogue(latestUrl(page), page)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList()

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val search = query.trim()
        if (search.isEmpty()) return fetchCatalogue(popularUrl(page), page)
        // El buscador del sitio no pagina: devuelve todas las coincidencias de una vez.
        if (page > 1) return AnimesPage(emptyList(), false)

        val url = "$baseUrl/wp-json/yan/v1/buscar".toHttpUrl().newBuilder()
            .addQueryParameter("q", search)
            .build()
            .toString()

        val results = runCatching {
            client.get(url).parseAs<List<SearchItem>>()
        }.getOrDefault(emptyList())

        val animes = results.mapNotNull { item ->
            val href = item.url?.trim().orEmpty()
            // El buscador también devuelve películas, pero esta extensión solo trabaja con series.
            if (!href.startsWith("$baseUrl/serie/")) return@mapNotNull null
            val title = item.title?.trim().orEmpty()
            if (title.isBlank()) return@mapNotNull null

            SAnime.create().apply {
                this.title = title
                this.url = href.removePrefix(baseUrl)
                thumbnail_url = item.image?.takeIf(String::isNotBlank)
            }
        }.distinctBy(SAnime::url)

        return AnimesPage(animes, false)
    }

    private fun popularUrl(page: Int): String = when {
        page <= 1 -> "$baseUrl/serie/?orden=populares"
        else -> "$baseUrl/serie/page/$page/?orden=populares"
    }

    private fun latestUrl(page: Int): String = when {
        page <= 1 -> "$baseUrl/serie/"
        else -> "$baseUrl/serie/page/$page/"
    }

    private suspend fun fetchCatalogue(url: String, page: Int): AnimesPage {
        val document = client.get(url).useAsJsoup()

        val animes = document.select("article.yc-card").mapNotNull { card ->
            val link = card.selectFirst("h2.yc-title a[href]")
                ?: card.selectFirst("a.yc-media[href]")
                ?: return@mapNotNull null
            val href = link.absUrl("href").takeIf { it.startsWith(baseUrl) } ?: return@mapNotNull null
            val title = card.selectFirst("h2.yc-title")?.text()?.trim().orEmpty()
            if (title.isBlank()) return@mapNotNull null

            SAnime.create().apply {
                this.title = title
                this.url = href.removePrefix(baseUrl)
                thumbnail_url = card.selectFirst("a.yc-media img, img")?.let { image ->
                    image.absUrl("src").ifBlank { image.attr("src") }
                }?.takeIf { it.startsWith("http") }
            }
        }.distinctBy(SAnime::url)

        val hasNextPage = document.select("nav.yan-pager a.page-numbers[href]").any { anchor ->
            anchor.text().trim().toIntOrNull()?.let { it > page } == true
        }

        return AnimesPage(animes, hasNextPage)
    }

    // ============================== Detalle y episodios ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val document = client.get(baseUrl + anime.url).useAsJsoup()

        val updatedAnime = if (fetchDetails) {
            anime.apply {
                document.selectFirst("h1.ypp-hero-title")?.text()?.trim()
                    ?.takeIf(String::isNotBlank)
                    ?.let { title = it }

                (
                    document.selectFirst(".yan-ficha-poster img[src]")
                        ?: document.selectFirst(".ypp-hero-img[src]")
                    )
                    ?.let { image -> image.absUrl("src").ifBlank { image.attr("src") } }
                    ?.takeIf(String::isNotBlank)
                    ?.let { thumbnail_url = it }

                document.selectFirst("p.ypp-syn")?.text()?.trim()
                    ?.takeIf(String::isNotBlank)
                    ?.let { description = it }

                genre = document.select("a[href*='/genre/'], a[href*='/tematica/']")
                    .map { it.text().trim() }
                    .filter(String::isNotBlank)
                    .distinct()
                    .joinToString(", ")
                    .ifBlank { null }

                val statusText = document.select("dl.yan-facts div.yan-fact")
                    .firstOrNull { it.selectFirst("dt")?.text()?.trim() == "Estado" }
                    ?.selectFirst("dd")
                    ?.text()
                    .orEmpty()

                status = when {
                    statusText.contains("finaliz", true) -> SAnime.COMPLETED
                    statusText.contains("emisi", true) -> SAnime.ONGOING
                    else -> SAnime.UNKNOWN
                }
            }
        } else {
            anime
        }

        // Todas las temporadas vienen en la misma página: un grid por cada data-season.
        val updatedEpisodes = if (fetchEpisodes) {
            document.select("div.ypp-grid.is-eps[data-season] button.ypp-ep[data-url]")
                .mapNotNull { button ->
                    val href = button.attr("data-url").trim()
                        .takeIf { it.startsWith(baseUrl) } ?: return@mapNotNull null
                    val label = button.attr("data-label").trim()
                    val number = button.attr("data-ep-num").toFloatOrNull()
                        ?: EPISODE_NUMBER_REGEX.find(label)?.groupValues?.get(1)?.toFloatOrNull()
                        ?: 0f

                    SEpisode.create().apply {
                        name = label.ifBlank { "Episodio ${number.toInt()}" }
                        url = href.removePrefix(baseUrl)
                        episode_number = number
                        date_upload = 0L
                    }
                }
                .distinctBy(SEpisode::url)
                .sortedWith(compareBy({ seasonOf(it.url) }, SEpisode::episode_number))
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun seasonOf(url: String): Int = SEASON_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    // ============================== Servidores y vídeos ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = baseUrl + episode.url
        val document = client.get(episodeUrl).useAsJsoup()

        val hosters = document.select("button.ypp-src[data-yan-act=pick-src][data-url]")
            .filter { it.attr("data-locked") != "1" }
            .mapNotNull { button ->
                val url = button.attr("data-url").trim()
                    .takeIf { it.startsWith("http") } ?: return@mapNotNull null
                val name = button.attr("data-name").trim().ifBlank { "Servidor" }
                val language = languageLabel(button)

                Hoster(
                    hosterUrl = url,
                    hosterName = if (language.isBlank()) name else "$language · $name",
                    internalData = episodeUrl,
                )
            }
            .distinctBy { it.hosterUrl to it.hosterName }

        // Mueve el servidor elegido al inicio y deja los demás detrás como respaldo.
        val preferred = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_AUTO).orEmpty()
        if (preferred.isBlank()) return hosters

        return hosters.sortedBy { hoster ->
            if (hosterMatches(hoster, preferred)) 0 else 1
        }
    }

    private fun languageLabel(button: org.jsoup.nodes.Element): String = when (button.closest("div[data-grid=server]")?.attr("data-lang")?.lowercase(Locale.ROOT)) {
        "mx" -> "Latino"
        "es" -> "Castellano"
        "kr", "cn", "th", "jp" -> "Subtitulado"
        else -> ""
    }

    private fun hosterMatches(hoster: Hoster, preferred: String): Boolean {
        val host = hoster.hosterUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
        val name = hoster.hosterName.lowercase(Locale.ROOT)
        val aliases = SERVER_ALIASES[preferred].orEmpty()
        return aliases.any { alias -> host.contains(alias) || name.contains(alias) }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        if (!hoster.hosterUrl.startsWith("http")) return emptyList()
        // Doodstream y Lulu rotan de dominio y la web sigue incrustando espejos muertos
        // (dsvplay.com, luluvdo.com...). Se corrige el host antes de pedir nada.
        val url = mirrorUrl(hoster.hosterUrl)

        val host = url.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
        val referer = hoster.internalData.ifBlank { "$baseUrl/" }
        val prefix = "${hoster.hosterName} · "
        val videoHeaders = headers.newBuilder().set("Referer", referer).build()

        // 1) Extractor específico del servidor.
        val server = serverOf(host)
        val primary = attempt {
            when (server) {
                "filemoon" -> filemoon.videosFromUrl(url, prefix, videoHeaders, referer)
                "earnvid", "vidhide" -> vidHide.videosFromUrl(url) { "$prefix$it" }
                "dood" -> dood.videosFromUrl(url, prefix)
                "lulu" -> lulu.videosFromUrl(url, prefix)
                "okru" -> okru.videosFromUrl(url, prefix)
                "streamwish" -> streamWish.videosFromUrl(url) { "$prefix$it" }
                "mp4upload" -> mp4upload.videosFromUrl(url, videoHeaders, prefix)
                "yourupload" -> yourUpload.videoFromUrl(url, videoHeaders, prefix = prefix)
                else -> emptyList()
            }
        }
        if (primary.isNotEmpty()) return primary

        // 2) Respaldo: lee la página del reproductor (plana o empaquetada) y busca el m3u8.
        //    Cubre Earnvid/Filemoon/Lulu cuando cambian de formato o de dominio.
        if (server != "abyss" && server != "okru") {
            val fallback = attempt { hlsFromEmbedPage(url, referer, prefix) }
            if (fallback.isNotEmpty()) return fallback
        }

        // 3) Último recurso con WebView (Abyss y reproductores desconocidos).
        return attempt { universal.videosFromUrl(url, videoHeaders, prefix = prefix) }
    }

    // Reescribe los dominios caídos al espejo activo, conservando ruta y parámetros.
    private fun mirrorUrl(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return url
        val host = parsed.host.lowercase(Locale.ROOT)
        val mirror = MIRROR_HOSTS.entries
            .firstOrNull { (dead, _) -> host == dead || host.endsWith(".$dead") }
            ?.value
            ?: return url
        return parsed.newBuilder().host(mirror).build().toString()
    }

    private suspend inline fun attempt(block: () -> List<Video>): List<Video> = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    private fun serverOf(host: String): String? {
        if (host == "ok.ru" || host.endsWith(".ok.ru")) return "okru"
        return SERVER_ALIASES.entries.firstOrNull { (key, aliases) ->
            key != "okru" && aliases.any { alias -> host.contains(alias) }
        }?.key
    }

    // Descarga el reproductor y busca cualquier playlist .m3u8 (también dentro de scripts packed).
    private fun hlsFromEmbedPage(url: String, referer: String, prefix: String): List<Video> {
        val pageUrl = url.toHttpUrl()
        val pageHeaders = headers.newBuilder().set("Referer", referer).build()
        val html = client.newCall(GET(url, pageHeaders)).execute().use { it.body.string() }

        val texts = buildList {
            if (html.contains("eval(function(p,a,c,k,e")) autoUnpacker(html)?.let(::add)
            add(html)
        }

        val playlists = texts
            .flatMap { text -> M3U8_REGEX.findAll(text.replace("\\/", "/")).map { it.groupValues[1] }.toList() }
            .mapNotNull { pageUrl.resolve(it)?.toString() }
            .distinct()

        return playlists.flatMap { playlist ->
            playlistUtils.extractFromHls(playlist, referer = url, videoNameGen = { quality -> "$prefix$quality" })
        }
    }

    private val filemoon by lazy { FilemoonExtractor(client) }
    private val vidHide by lazy { VidHideExtractor(client, headers) }
    private val dood by lazy { DoodExtractor(client) }
    private val okru by lazy { OkruExtractor(client, headers) }
    private val streamWish by lazy { StreamWishExtractor(client, headers) }
    private val mp4upload by lazy { Mp4uploadExtractor(client) }
    private val yourUpload by lazy { YourUploadExtractor(client) }
    private val universal by lazy { UniversalExtractor(client) }
    private val lulu by lazy { LuluExtractor(client, headers) }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    @Serializable
    private class SearchItem(
        @SerialName("t") val title: String? = null,
        @SerialName("u") val url: String? = null,
        @SerialName("i") val image: String? = null,
    )

    private class ChallengeInterceptor(private val host: String) : Interceptor {
        @Volatile
        private var cookie: String? = null

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            // La cookie solo pertenece a la web; no se envía a los servidores de vídeo.
            if (!request.url.host.endsWith(host)) return chain.proceed(request)

            val cached = cookie
            val firstRequest = if (cached != null) {
                request.newBuilder().header("Cookie", cached).build()
            } else {
                request
            }

            val response = chain.proceed(firstRequest)
            if (response.code != 503) return response

            val body = response.peekBody(MAX_BODY_BYTES).string()
            val challenge = CHALLENGE_COOKIE_REGEX.find(body)?.value ?: return response
            response.close()
            cookie = challenge

            return chain.proceed(request.newBuilder().header("Cookie", challenge).build())
        }

        private companion object {
            const val MAX_BODY_BYTES = 64L * 1024
            val CHALLENGE_COOKIE_REGEX = Regex("""ypg_chal=[^;']+""")
        }
    }

    private companion object {
        const val PREF_SERVER_KEY = "preferred_server"
        const val PREF_SERVER_AUTO = ""

        val SERVER_NAMES = listOf(
            "Automático (orden del sitio)",
            "Earnvid",
            "Filemoon",
            "Ok.ru",
            "Abyss",
            "Doodstream",
            "Lulu",
            "StreamWish",
            "VidHide",
            "MP4Upload",
            "YourUpload",
        )
        val SERVER_VALUES = listOf(
            PREF_SERVER_AUTO,
            "earnvid",
            "filemoon",
            "okru",
            "abyss",
            "dood",
            "lulu",
            "streamwish",
            "vidhide",
            "mp4upload",
            "yourupload",
        )

        // Alias de host (o de nombre del botón) por servidor. Los espejos cambian a menudo:
        // para añadir uno nuevo basta con agregar su dominio aquí.
        val SERVER_ALIASES = mapOf(
            "earnvid" to listOf(
                "morencius",
                "earnvid",
                "smoothpre",
                "dhtpre",
                "peytonepre",
                "ryderjet",
                "minochinos",
                "dinisglows",
            ),
            "filemoon" to listOf("byse", "filemoon", "moonplayer", "fviplions", "f16px", "398fitus"),
            "okru" to listOf("ok.ru", "okru"),
            "abyss" to listOf("abyss", "hydrax", "short.icu"),
            "dood" to listOf(
                "dsvplay", "ds2play", "ds2video", "dood", "doodstream", "my3cloud",
                "d000d", "d0000d", "d0o0d", "do0od", "do7go", "doply", "playmogo",
                "vide0", "vidply", "d-s.io",
            ),
            "lulu" to listOf("lulu", "luluvido", "luplaylu", "lulustream"),
            "streamwish" to listOf("streamwish", "wishembed", "filelions", "strwish"),
            "vidhide" to listOf("vidhide", "ahvsh", "streamhide", "guccihide", "streamvid", "kinoger", "vhide"),
            "mp4upload" to listOf("mp4upload"),
            "yourupload" to listOf("yourupload", "yourup"),
        )

        // Espejos que ya no resuelven -> dominio activo (redirige al servidor real).
        // Doodstream: dsvplay y compañía dejaron de existir; doodstream.com sigue siendo la entrada
        // oficial y redirige al espejo vivo (hoy my3cloud.com).
        // Lulu: luluvdo/luluvid dejaron de existir; luluvido.com sirve el reproductor actual.
        val MIRROR_HOSTS = mapOf(
            "dsvplay.com" to "doodstream.com",
            "ds2play.com" to "doodstream.com",
            "ds2video.com" to "doodstream.com",
            "d000d.com" to "doodstream.com",
            "d0000d.com" to "doodstream.com",
            "d0o0d.com" to "doodstream.com",
            "do0od.com" to "doodstream.com",
            "do7go.com" to "doodstream.com",
            "doply.net" to "doodstream.com",
            "playmogo.com" to "doodstream.com",
            "vide0.net" to "doodstream.com",
            "vidply.com" to "doodstream.com",
            "d-s.io" to "doodstream.com",
            "luluvdo.com" to "luluvido.com",
            "luluvid.com" to "luluvido.com",
        )

        val M3U8_REGEX = Regex("""["']((?:https?:)?//[^"'\s]+\.m3u8[^"'\s]*|/[^"'\s]+\.m3u8[^"'\s]*)["']""")
        val SEASON_REGEX = Regex("""-(\d+)x\d+/?$""")
        val EPISODE_NUMBER_REGEX = Regex("""[Tt](\d+)\s*[•·]\s*[Ee](\d+(?:\.\d+)?)""")
    }
}
