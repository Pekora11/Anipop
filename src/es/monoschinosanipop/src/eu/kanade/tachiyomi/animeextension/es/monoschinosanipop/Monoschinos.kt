package eu.kanade.tachiyomi.animeextension.es.monoschinosanipop

import android.content.SharedPreferences
import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.savefileextractor.SavefileExtractor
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
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale

@Source
abstract class Monoschinos :
    AniSource(),
    ConfigurableAnimeSource {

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

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4)

    override fun headersBuilder() = super.headersBuilder()
        .set("Accept-Language", "es-ES,es;q=0.9")
        .set("Referer", "$baseUrl/")

    // ============================== Catálogo ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchCatalogue("$baseUrl/animes?p=$page", page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchCatalogue("$baseUrl/emision?p=$page", page)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Los filtros solo se aplican al explorar el catálogo (búsqueda vacía)"),
        GenreFilter(),
        CategoryFilter(),
        YearFilter(),
        LetterFilter(),
    )

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val search = query.trim()
        if (search.isNotEmpty()) {
            val url = "$baseUrl/buscar".toHttpUrl().newBuilder()
                .addQueryParameter("q", search)
                .addQueryParameter("p", page.toString())
                .build()
            return fetchCatalogue(url.toString(), page)
        }

        val url = "$baseUrl/animes".toHttpUrl().newBuilder().apply {
            filters.filterIsInstance<GenreFilter>().firstOrNull()?.selected()?.let {
                addQueryParameter("genero[]", it)
            }
            filters.filterIsInstance<CategoryFilter>().firstOrNull()?.selected()?.let {
                addQueryParameter("categoria", it)
            }
            filters.filterIsInstance<YearFilter>().firstOrNull()?.selected()?.let {
                addQueryParameter("fecha", it)
            }
            filters.filterIsInstance<LetterFilter>().firstOrNull()?.selected()?.let {
                addQueryParameter("letra", it)
            }
            addQueryParameter("p", page.toString())
        }.build()

        return fetchCatalogue(url.toString(), page)
    }

    private suspend fun fetchCatalogue(url: String, page: Int): AnimesPage {
        val document = client.get(url).useAsJsoup()

        val animes = document.select("a.card-wrap[href]").mapNotNull { anchor ->
            val href = anchor.absUrl("href").takeIf { it.startsWith(baseUrl) } ?: return@mapNotNull null
            if (!href.contains("/anime/")) return@mapNotNull null

            val title = anchor.selectFirst("h3.card-title")?.text()?.trim().orEmpty()
            if (title.isBlank()) return@mapNotNull null

            SAnime.create().apply {
                this.title = title
                setUrlWithoutDomain(href)
                thumbnail_url = anchor.selectFirst("img.card-img, img")?.let(::imageUrl)
            }
        }.distinctBy(SAnime::url)

        val hasNextPage = document.selectFirst("a[rel=next]") != null

        return AnimesPage(animes, hasNextPage)
    }

    private fun imageUrl(image: Element): String? {
        val raw = image.attr("data-src").ifBlank { image.attr("src") }.trim()
        if (raw.isBlank() || raw.contains("/img/anime.png")) return null
        return when {
            raw.startsWith("http") -> raw
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("/") -> baseUrl + raw
            else -> "$baseUrl/$raw"
        }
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
                document.selectFirst("h1")?.text()?.trim()
                    ?.takeIf(String::isNotBlank)
                    ?.let { title = it }

                document.selectFirst("meta[property=og:image]")?.attr("content")
                    ?.takeIf(String::isNotBlank)
                    ?.let { thumbnail_url = it }

                val synopsis = document.selectFirst("p[class*='text-white/75']")?.text()?.trim()
                    ?: document.select("p")
                        .firstOrNull { it.attr("style").contains("text-wrap", ignoreCase = true) }
                        ?.text()
                        ?.trim()
                if (!synopsis.isNullOrBlank()) description = synopsis

                genre = document.select("a[href*='/genero/']")
                    .map { it.text().trim() }
                    .filter(String::isNotBlank)
                    .distinct()
                    .joinToString(", ")
                    .ifBlank { null }

                status = parseStatus(document)
            }
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) {
            fetchEpisodes(document, episodes)
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun parseStatus(document: Document): Int {
        val status = document.select("dt")
            .firstOrNull { it.text().equals("Estado", ignoreCase = true) }
            ?.nextElementSibling()
            ?.text()
            ?.trim()
            .orEmpty()

        return when {
            status.contains("finaliz", ignoreCase = true) -> SAnime.COMPLETED
            status.contains("emisi", ignoreCase = true) ||
                status.contains("estreno", ignoreCase = true) ||
                status.contains("próxim", ignoreCase = true) ||
                status.contains("proxim", ignoreCase = true) -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
    }

    private suspend fun fetchEpisodes(document: Document, fallback: List<SEpisode>): List<SEpisode> {
        val ajaxUrl = document.selectFirst("section.caplist[data-ajax]")
            ?.attr("data-ajax")
            ?.trim()
            .orEmpty()

        val caps = ajaxUrl.takeIf(String::isNotBlank)
            ?.let { runCatching { fetchCaps(it) }.getOrNull() }
            .orEmpty()

        val episodes = caps.mapNotNull { cap ->
            val link = cap.url.trim()
            if (link.isBlank()) return@mapNotNull null

            SEpisode.create().apply {
                setUrlWithoutDomain(link)
                name = "Episodio ${formatEpisodeNumber(cap.episodio)}"
                episode_number = cap.episodio.toFloat()
                date_upload = 0L
            }
        }.distinctBy(SEpisode::url).sortedBy(SEpisode::episode_number)

        return episodes.ifEmpty { episodeLinks(document) }.ifEmpty { fallback }
    }

    private suspend fun fetchCaps(ajaxUrl: String): List<CapDto> {
        val pagination = client.get(ajaxUrl).parseAs<CapsPaginationDto>()
        val perPage = pagination.perpage.takeIf { it > 0 } ?: DEFAULT_PER_PAGE
        val total = pagination.eps.size
        if (total == 0) return emptyList()

        val pages = (total + perPage - 1) / perPage
        val paginateUrl = pagination.paginateUrl.ifBlank {
            ajaxUrl.replace("ajax_pagination", "caplist")
        }

        val caps = mutableListOf<CapDto>()
        for (page in 1..pages) {
            val url = paginateUrl.toHttpUrl().newBuilder()
                .addQueryParameter("p", page.toString())
                .build()
                .toString()

            val pageCaps = runCatching { client.get(url).parseAs<CapsPageDto>() }
                .getOrNull()
                ?.caps
                ?: continue

            if (pageCaps.isEmpty()) break
            caps += pageCaps
        }

        return caps
    }

    private fun episodeLinks(document: Document): List<SEpisode> = document
        .select("a[href*='/ver/']")
        .mapNotNull { anchor ->
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            val number = EPISODE_NUMBER_REGEX.find(href)?.groupValues?.get(1)?.toFloatOrNull()
                ?: return@mapNotNull null

            SEpisode.create().apply {
                setUrlWithoutDomain(href)
                name = "Episodio ${formatEpisodeNumber(number.toDouble())}"
                episode_number = number
                date_upload = 0L
            }
        }
        .distinctBy(SEpisode::url)
        .sortedBy(SEpisode::episode_number)

    private fun formatEpisodeNumber(number: Double): String = if (number % 1.0 == 0.0) number.toInt().toString() else number.toString()

    // ============================== Servidores y vídeos ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = baseUrl + episode.url
        val document = client.get(episodeUrl).useAsJsoup()

        val hosters = document.select(".play-video[data-player]")
            .mapNotNull { anchor ->
                val playerUrl = decodePlayer(anchor.attr("data-player")) ?: return@mapNotNull null

                Hoster(
                    hosterUrl = playerUrl,
                    hosterName = prettyServerName(anchor.text()),
                    internalData = episodeUrl,
                )
            }
            .distinctBy(Hoster::hosterUrl)

        // Mueve el servidor elegido al inicio y deja los demás detrás como respaldo.
        val preferred = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_AUTO).orEmpty()
        if (preferred.isBlank()) return hosters

        return hosters.sortedBy { hoster ->
            if (hosterMatches(hoster, preferred)) 0 else 1
        }
    }

    private fun decodePlayer(value: String): String? {
        val raw = value.trim()
        if (raw.isEmpty()) return null
        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            return raw
        }

        val decoded = runCatching {
            String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8)
        }.recoverCatching {
            String(Base64.decode(raw, Base64.URL_SAFE), Charsets.UTF_8)
        }.getOrNull()?.trim()

        return when {
            decoded == null -> null
            decoded.startsWith("http://", ignoreCase = true) ||
                decoded.startsWith("https://", ignoreCase = true) -> decoded
            decoded.startsWith("//") -> "https:$decoded"
            else -> null
        }
    }

    private fun prettyServerName(raw: String): String {
        val name = raw.trim().ifBlank { "Servidor" }
        return SERVER_LABELS[name.lowercase(Locale.ROOT)]
            ?: name.replaceFirstChar {
                if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString()
            }
    }

    private fun hosterMatches(hoster: Hoster, preferred: String): Boolean {
        val host = hoster.hosterUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
        val name = hoster.hosterName.lowercase(Locale.ROOT)
        val aliases = SERVER_ALIASES[preferred].orEmpty()
        return aliases.any { alias -> host.contains(alias) || name.contains(alias) }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        if (!url.startsWith("http")) return emptyList()

        val host = url.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
        val referer = hoster.internalData.ifBlank { "$baseUrl/" }
        val prefix = "Monoschinos · ${hoster.hosterName} - "
        val videoHeaders = headers.newBuilder().set("Referer", referer).build()

        if (url.substringBefore('?').endsWith(".mp4", ignoreCase = true)) {
            return listOf(
                Video(
                    videoUrl = url,
                    videoTitle = "${prefix}Directo",
                    headers = videoHeaders,
                ),
            )
        }

        val videos = runCatching {
            when {
                host.contains("mega.nz") || host.contains("mega.co.nz") ->
                    mega.videosFromUrl(url, prefix)

                host.contains("filemoon") || host.contains("bysekoze") || host.contains("fviplions") ->
                    filemoon.videosFromUrl(url, prefix, videoHeaders, referer)

                host.contains("dood") || host.contains("dsvplay") || host.contains("ds2play") ->
                    dood.videoFromUrl(url, prefix)?.let(::listOf).orEmpty()

                host.contains("voe") -> voe.videosFromUrl(url, prefix)
                host.contains("mp4upload") -> mp4upload.videosFromUrl(url, videoHeaders, prefix)
                host.contains("mixdrop") || host.contains("mxdrop") ->
                    mixdrop.videosFromUrl(url, prefix = prefix, referer = referer)

                host.contains("lulu") -> lulu.videosFromUrl(url, prefix)
                host.contains("savefile") -> savefile.videosFromUrl(url, prefix, videoHeaders)
                host.contains("streamwish") || host.contains("swish") ->
                    streamwish.videosFromUrl(url, prefix)

                host.contains("vidhide") || host.contains("vhide") ->
                    vidhide.videosFromUrl(url) { quality -> "$prefix$quality" }

                host == "ok.ru" || host.endsWith(".ok.ru") -> okru.videosFromUrl(url, prefix)
                host.contains("yourupload") -> yourUpload.videoFromUrl(url, videoHeaders, prefix = prefix)
                else -> emptyList()
            }
        }.getOrElse { emptyList() }

        if (videos.isNotEmpty()) return videos

        return runCatching {
            universal.videosFromUrl(url, videoHeaders, prefix = prefix)
        }.getOrElse { emptyList() }
    }

    private val mega by lazy { MegaExtractor(client, headers) }
    private val filemoon by lazy { FilemoonExtractor(client) }
    private val dood by lazy { DoodExtractor(client) }
    private val voe by lazy { VoeExtractor(client, headers) }
    private val mp4upload by lazy { Mp4uploadExtractor(client) }
    private val mixdrop by lazy { MixDropExtractor(client) }
    private val lulu by lazy { LuluExtractor(client, headers) }
    private val savefile by lazy { SavefileExtractor(client, preferences) }
    private val streamwish by lazy { StreamWishExtractor(client, headers) }
    private val vidhide by lazy { VidHideExtractor(client, headers) }
    private val okru by lazy { OkruExtractor(client, headers) }
    private val yourUpload by lazy { YourUploadExtractor(client) }
    private val universal by lazy { UniversalExtractor(client) }

    private companion object {
        const val DEFAULT_PER_PAGE = 50

        const val PREF_SERVER_KEY = "preferred_server"
        const val PREF_SERVER_AUTO = ""

        val SERVER_NAMES = listOf(
            "Automático (orden del sitio)",
            "StreamWish",
            "VidHide",
            "Filemoon",
            "Doodstream",
            "Mega",
            "VOE",
            "MixDrop",
            "MP4Upload",
            "OK.ru",
            "YourUpload",
            "Lulu",
            "SaveFiles",
        )
        val SERVER_VALUES = listOf(
            PREF_SERVER_AUTO,
            "streamwish",
            "vidhide",
            "filemoon",
            "doodstream",
            "mega",
            "voe",
            "mixdrop",
            "mp4upload",
            "okru",
            "yourupload",
            "lulu",
            "savefiles",
        )
        val SERVER_ALIASES = mapOf(
            "streamwish" to listOf("streamwish", "swish", "sfastwish"),
            "vidhide" to listOf("vidhide", "vidhidepro", "vidhidevip", "vhide"),
            "filemoon" to listOf("filemoon", "bysekoze", "fviplions"),
            "doodstream" to listOf("dood", "dsvplay", "ds2play", "doodstream"),
            "mega" to listOf("mega.nz", "mega.co.nz", "mega"),
            "voe" to listOf("voe", "voe.sx"),
            "mixdrop" to listOf("mixdrop", "mxdrop"),
            "mp4upload" to listOf("mp4upload"),
            "okru" to listOf("ok.ru", "okru"),
            "yourupload" to listOf("yourupload", "yupload"),
            "lulu" to listOf("lulu", "luluvdo"),
            "savefiles" to listOf("savefile", "savefiles"),
        )

        val SERVER_LABELS = mapOf(
            "doodstream" to "Doodstream",
            "filemoon" to "Filemoon",
            "lulu" to "Lulu",
            "mega" to "Mega",
            "mp4upload" to "MP4Upload",
            "mxdrop" to "MixDrop",
            "okru" to "OK.ru",
            "savefiles" to "SaveFiles",
            "streamwish" to "StreamWish",
            "vidhide" to "VidHide",
            "voe" to "VOE",
            "yourupload" to "YourUpload",
        )

        val EPISODE_NUMBER_REGEX = Regex("""-episodio-(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)

        val GENRE_LABELS = arrayOf(
            "Todos",
            "Acción",
            "Aventura",
            "Carreras",
            "Ciencia Ficción",
            "Comedia",
            "Cyberpunk",
            "Deportes",
            "Drama",
            "Ecchi",
            "Escolares",
            "Fantasía",
            "Gore",
            "Harem",
            "Horror",
            "Josei",
            "Lucha",
            "Magia",
            "Mecha",
            "Militar",
            "Misterio",
            "Música",
            "Parodias",
            "Psicológico",
            "Recuerdos de la vida",
            "Seinen",
            "Shojo",
            "Shonen",
            "Sobrenatural",
            "Vampiros",
            "Yaoi",
            "Yuri",
            "Latino",
            "Espacial",
            "Histórico",
            "Samurai",
            "Artes Marciales",
            "Demonios",
            "Romance",
            "Demencia",
            "Policía",
            "Castellano",
            "Historia paralela",
            "Aenime",
            "Blu-ray",
            "Monogatari",
            "Suspenso",
            "Isekai",
        )
        val GENRE_VALUES = arrayOf(
            "",
            "accion",
            "aventura",
            "carreras",
            "ciencia-ficcion",
            "comedia",
            "cyberpunk",
            "deportes",
            "drama",
            "ecchi",
            "escolares",
            "fantasia",
            "gore",
            "harem",
            "horror",
            "josei",
            "lucha",
            "magia",
            "mecha",
            "militar",
            "misterio",
            "musica",
            "parodias",
            "psicologico",
            "recuerdos-de-la-vida",
            "seinen",
            "shojo",
            "shonen",
            "sobrenatural",
            "vampiros",
            "yaoi",
            "yuri",
            "latino",
            "espacial",
            "historico",
            "samurai",
            "artes-marciales",
            "demonios",
            "romance",
            "dementia",
            "policia",
            "castellano",
            "historia-paralela",
            "aenime",
            "blu-ray",
            "monogatari",
            "suspenso",
            "isekai",
        )

        val CATEGORY_LABELS = arrayOf(
            "Todos",
            "Anime",
            "OVA",
            "Película",
            "Especial",
            "Corto",
            "ONA",
            "Donghua",
            "Sin censura",
            "Preestreno",
            "Película 1080p",
            "Audio japonés",
        )
        val CATEGORY_VALUES = arrayOf(
            "",
            "anime",
            "ova",
            "pelicula",
            "especial",
            "corto",
            "ona",
            "donghua",
            "sin-censura",
            "preestreno",
            "pelicula-1080p",
            "audio-japones",
        )

        val YEARS = arrayOf("Todos") + (2026 downTo 1982).map(Int::toString).toTypedArray()

        val LETTERS = arrayOf("Todos", "0-9") + ('A'..'Z').map(Char::toString).toTypedArray()
    }

    private class GenreFilter : AnimeFilter.Select<String>("Género", GENRE_LABELS) {
        fun selected(): String? = GENRE_VALUES.getOrNull(state)?.takeIf(String::isNotBlank)
    }

    private class CategoryFilter : AnimeFilter.Select<String>("Categoría", CATEGORY_LABELS) {
        fun selected(): String? = CATEGORY_VALUES.getOrNull(state)?.takeIf(String::isNotBlank)
    }

    private class YearFilter : AnimeFilter.Select<String>("Año", YEARS) {
        fun selected(): String? = values.getOrNull(state)?.takeIf { it != "Todos" }
    }

    private class LetterFilter : AnimeFilter.Select<String>("Letra", LETTERS) {
        fun selected(): String? = when (val value = values.getOrNull(state)) {
            null, "Todos" -> null
            "0-9" -> "09"
            else -> value
        }
    }

    @Serializable
    private class CapsPaginationDto(
        val eps: List<EpisodeNumberDto> = emptyList(),
        val perpage: Int = DEFAULT_PER_PAGE,
        @SerialName("paginate_url") val paginateUrl: String = "",
    )

    @Serializable
    private class EpisodeNumberDto(
        val num: Int = 0,
    )

    @Serializable
    private class CapsPageDto(
        val caps: List<CapDto> = emptyList(),
    )

    @Serializable
    private class CapDto(
        val episodio: Double = 0.0,
        val url: String = "",
    )
}
