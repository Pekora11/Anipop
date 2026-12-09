package eu.kanade.tachiyomi.animeextension.es.animejlanipop

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import aniyomi.lib.burstcloudextractor.BurstCloudExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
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
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

@Source
abstract class AnimeJL :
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

    override fun headersBuilder() = super.headersBuilder()
        .set("Accept-Language", "es-ES,es;q=0.9")
        .set("Referer", "$baseUrl/")

    // ============================== Catálogo ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchCatalogue("$baseUrl/animes?order=views&page=$page", page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchCatalogue("$baseUrl/animes?order=updated&page=$page", page)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Los filtros se aplican al explorar el catálogo"),
        TypeFilter(),
        GenreFilter(),
        StatusFilter(),
        YearFilter(),
        OrderFilter(),
    )

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = "$baseUrl/animes".toHttpUrl().newBuilder().apply {
            query.trim().takeIf(String::isNotBlank)?.let { addQueryParameter("q", it) }
            filters.filterIsInstance<TypeFilter>().firstOrNull()?.selected()?.let { addQueryParameter("tipo[]", it) }
            filters.filterIsInstance<GenreFilter>().firstOrNull()?.selected()?.let { addQueryParameter("genre[]", it) }
            filters.filterIsInstance<StatusFilter>().firstOrNull()?.selected()?.let { addQueryParameter("estado[]", it) }
            filters.filterIsInstance<YearFilter>().firstOrNull()?.selected()?.let { addQueryParameter("year[]", it) }
            filters.filterIsInstance<OrderFilter>().firstOrNull()?.selected()?.let { addQueryParameter("order", it) }
            addQueryParameter("page", page.toString())
        }.build().toString()

        return fetchCatalogue(url, page)
    }

    private suspend fun fetchCatalogue(url: String, page: Int): AnimesPage {
        val document = client.get(url).useAsJsoup()

        val animes = document.select("ul.ListAnimes li article").mapNotNull { article ->
            val link = article.selectFirst("a[href*='/anime/']") ?: return@mapNotNull null
            val href = link.absUrl("href").takeIf { it.startsWith(baseUrl) } ?: return@mapNotNull null
            val title = article.selectFirst("h3.Title")?.text()?.trim().orEmpty()
            if (title.isBlank()) return@mapNotNull null

            SAnime.create().apply {
                this.title = title
                this.url = href.removePrefix(baseUrl)
                thumbnail_url = article.selectFirst("figure img")?.let { image ->
                    image.absUrl("src").ifBlank { image.attr("src") }
                }?.takeIf(String::isNotBlank)
            }
        }.distinctBy(SAnime::url)

        val lastPage = document.select("ul.pagination a.page-link[href]")
            .mapNotNull { it.absUrl("href").toHttpUrlOrNull()?.queryParameter("page")?.toIntOrNull() }
            .maxOrNull()

        return AnimesPage(animes, lastPage != null && lastPage > page)
    }

    // ============================== Detalle y episodios ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val animeUrl = anime.url.trimEnd('/')
        val document = client.get(baseUrl + animeUrl).useAsJsoup()

        val updatedAnime = if (fetchDetails) {
            anime.apply {
                document.selectFirst("div.Ficha h1.Title")?.text()?.trim()
                    ?.takeIf(String::isNotBlank)
                    ?.let { title = it }

                document.selectFirst("meta[property=og:image]")?.attr("content")
                    ?.takeIf(String::isNotBlank)
                    ?.let { thumbnail_url = it }

                document.selectFirst("div.FichaSections")?.text()?.trim()
                    ?.takeIf(String::isNotBlank)
                    ?.let { description = it }

                genre = document.select("nav.Nvgnrs a")
                    .map { it.text().trim() }
                    .filter(String::isNotBlank)
                    .distinct()
                    .joinToString(", ")
                    .ifBlank { null }

                status = when {
                    document.selectFirst("p.AnmStts")?.text()?.contains("emisi", true) == true -> SAnime.ONGOING
                    document.selectFirst("p.AnmStts")?.text()?.contains("finaliz", true) == true -> SAnime.COMPLETED
                    else -> SAnime.UNKNOWN
                }
            }
        } else {
            anime
        }

        // La lista de episodios se dibuja con JS desde: var episodes = [[10,"episodio-10",...]];
        val updatedEpisodes = if (fetchEpisodes) {
            val html = document.html()
            val block = EPISODES_REGEX.find(html)?.groupValues?.get(1).orEmpty()

            EPISODE_REGEX.findAll(block).mapNotNull { match ->
                val number = match.groupValues[1].toFloatOrNull() ?: return@mapNotNull null
                val slug = match.groupValues[2].trim()

                SEpisode.create().apply {
                    url = "$animeUrl/$slug"
                    name = "Episodio ${number.toInt()}"
                    episode_number = number
                    date_upload = 0L
                }
            }.distinctBy(SEpisode::url).sortedBy(SEpisode::episode_number).toList()
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    // ============================== Servidores y vídeos ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = baseUrl + episode.url
        val document = client.get(episodeUrl).useAsJsoup()

        // El sitio escribe los reproductores así: video[0] = '<iframe src="..."></iframe>';
        val players = IFRAME_REGEX.findAll(document.html()).associate { match ->
            match.groupValues[1] to match.groupValues[2]
        }
        if (players.isEmpty()) return emptyList()

        val hosters = document.select("ul.CapiTnv li[data-id]")
            .filter { !it.hasClass("vip-locked") }
            .mapNotNull { item ->
                val url = players[item.attr("data-id")]?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val option = item.selectFirst("a")?.text()?.trim().orEmpty()
                val provider = item.attr("title").trim()

                Hoster(
                    hosterUrl = url,
                    hosterName = listOf(provider, option)
                        .filter(String::isNotBlank)
                        .joinToString(" · ")
                        .ifBlank { "Servidor" },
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
        val prefix = "${hoster.hosterName} · "
        val videoHeaders = headers.newBuilder().set("Referer", referer).build()

        return runCatching {
            when {
                host.contains("voe") -> voe.videosFromUrl(url, prefix)
                host.contains("mega.nz") || host.contains("mega.co.nz") -> mega.videosFromUrl(url, prefix)
                host.contains("mp4upload") -> mp4uploadVideos(url, prefix)
                host == "ok.ru" || host.endsWith(".ok.ru") -> okru.videosFromUrl(url, prefix)
                host.contains("burstcloud") -> burstCloud.videoFromUrl(url, videoHeaders, hoster.hosterName, prefix)
                host.contains("yourupload") -> yourUpload.videoFromUrl(url, headers, prefix = prefix)
                else -> universal.videosFromUrl(url, videoHeaders, prefix = prefix)
            }
        }.getOrNull().orEmpty()
    }

    /** MP4Upload entrega el `<video src>` directo en el embed. */
    private suspend fun mp4uploadVideos(url: String, prefix: String): List<Video> {
        val videoHeaders = headers.newBuilder().set("Referer", "https://mp4upload.com/").build()
        val document = runCatching {
            client.get(url, videoHeaders).useAsJsoup()
        }.getOrNull()

        if (document != null) {
            val videoUrl = document.selectFirst("video[src]")?.attr("abs:src")
                ?.takeIf { it.startsWith("http") }
            if (videoUrl != null) {
                return listOf(Video(videoUrl = videoUrl, videoTitle = "${prefix}MP4Upload", headers = videoHeaders))
            }
        }

        return mp4uploadExtractor.videosFromUrl(url, headers, prefix = prefix)
    }

    private val mega by lazy { MegaExtractor(client, headers) }
    private val voe by lazy { VoeExtractor(client, headers) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val okru by lazy { OkruExtractor(client, headers) }
    private val burstCloud by lazy { BurstCloudExtractor(client) }
    private val yourUpload by lazy { YourUploadExtractor(client) }
    private val universal by lazy { UniversalExtractor(client) }

    private companion object {
        const val PREF_SERVER_KEY = "preferred_server"
        const val PREF_SERVER_AUTO = ""

        val SERVER_NAMES = listOf(
            "Automático (orden del sitio)",
            "Gupload",
            "Byse",
            "BurstCloud",
            "HGCloud",
            "Mega",
            "MP4Upload",
            "OK.ru",
            "VOE",
            "YourUpload",
        )
        val SERVER_VALUES = listOf(
            PREF_SERVER_AUTO,
            "gupload",
            "byse",
            "burstcloud",
            "hgcloud",
            "mega",
            "mp4upload",
            "okru",
            "voe",
            "yourupload",
        )
        val SERVER_ALIASES = mapOf(
            "gupload" to listOf("gupload"),
            "byse" to listOf("byse"),
            "burstcloud" to listOf("burstcloud"),
            "hgcloud" to listOf("hgcloud"),
            "mega" to listOf("mega.nz", "mega.co.nz", "mega"),
            "mp4upload" to listOf("mp4upload"),
            "okru" to listOf("ok.ru", "okru"),
            "voe" to listOf("voe"),
            "yourupload" to listOf("yourupload"),
        )

        val EPISODES_REGEX = Regex("""var episodes\s*=\s*(\[.*?]);""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val EPISODE_REGEX = Regex("""\[(\d+(?:\.\d+)?)\s*,\s*"([^"]+)"""")
        val IFRAME_REGEX = Regex("""video\[(\d+)]\s*=\s*'<iframe[^>]*src="([^"]+)"""")

        val TYPES = arrayOf("Todos", "Anime", "Ova", "Pelicula", "Donghua")
        val TYPE_VALUES = arrayOf("", "1", "2", "3", "7")

        val STATUS = arrayOf("Todos", "En emisión", "Finalizado", "Estreno")
        val STATUS_VALUES = arrayOf("", "0", "1", "2")

        val ORDER = arrayOf("Todos", "Por defecto", "Recientemente actualizados", "Nombre A-Z", "Nombre Z-A", "Calificación", "Vistas")
        val ORDER_VALUES = arrayOf("", "created", "updated", "titleaz", "titleza", "rating", "views")

        val YEARS = arrayOf("Todos") + (2026 downTo 1970).map(Int::toString).toTypedArray()

        val GENRE_LABELS = arrayOf(
            "Todos",
            "Acción",
            "Artes Marciales",
            "Aventuras",
            "Ciencia Ficción",
            "Comedia",
            "Cultivación",
            "Demencia",
            "Demonios",
            "Deportes",
            "Donghua",
            "Drama",
            "Ecchi",
            "Escolares",
            "Espacial",
            "Fantasia",
            "Gore",
            "Harem",
            "Hentai",
            "Historico",
            "Horror",
            "Isekai",
            "Josei",
            "Juegos",
            "Latino / Castellano",
            "Magia",
            "Mecha",
            "Militar",
            "Misterio",
            "Mitología",
            "Musica",
            "Parodia",
            "Policía",
            "Psicologico",
            "Recuentos de la vida",
            "Reencarnación",
            "Romance",
            "Samurai",
            "Seinen",
            "Shoujo",
            "Shounen",
            "Sin Censura",
            "Sobrenatural",
            "Superpoderes",
            "Suspenso",
            "Terror",
            "Vampiros",
            "Venganza",
            "Video Games",
            "Wuxia",
            "Xianxia",
            "Xuanhuan",
            "Yaoi",
            "Yuri",
        )
        val GENRE_VALUES = arrayOf(
            "",
            "1",
            "2",
            "3",
            "33",
            "9",
            "71",
            "40",
            "42",
            "27",
            "50",
            "10",
            "25",
            "22",
            "48",
            "6",
            "67",
            "32",
            "31",
            "43",
            "39",
            "45",
            "70",
            "11",
            "46",
            "38",
            "41",
            "44",
            "26",
            "73",
            "28",
            "13",
            "51",
            "29",
            "23",
            "72",
            "12",
            "69",
            "24",
            "36",
            "4",
            "68",
            "7",
            "5",
            "21",
            "20",
            "49",
            "74",
            "78",
            "75",
            "76",
            "77",
            "53",
            "52",
        )
    }

    private class TypeFilter : AnimeFilter.Select<String>("Tipo", TYPES) {
        fun selected(): String? = TYPE_VALUES[state].takeIf(String::isNotBlank)
    }

    private class GenreFilter : AnimeFilter.Select<String>("Género", GENRE_LABELS) {
        fun selected(): String? = GENRE_VALUES[state].takeIf(String::isNotBlank)
    }

    private class StatusFilter : AnimeFilter.Select<String>("Estado", STATUS) {
        fun selected(): String? = STATUS_VALUES[state].takeIf(String::isNotBlank)
    }

    private class OrderFilter : AnimeFilter.Select<String>("Orden", ORDER) {
        fun selected(): String? = ORDER_VALUES[state].takeIf(String::isNotBlank)
    }

    private class YearFilter : AnimeFilter.Select<String>("Año", YEARS) {
        fun selected(): String? = values.getOrNull(state)?.takeIf { it != "Todos" }
    }
}
