package eu.kanade.tachiyomi.animeextension.es.latanimeanipop

import android.content.SharedPreferences
import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.voeextractor.VoeExtractor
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
import java.util.Locale

@Source
abstract class Latanime :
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
        YearFilter(),
        LetterFilter(),
    )

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val search = query.trim()
        val url = if (search.isNotEmpty()) {
            "$baseUrl/buscar".toHttpUrl().newBuilder()
                .addQueryParameter("q", search)
                .addQueryParameter("p", page.toString())
                .build()
                .toString()
        } else {
            val builder = "$baseUrl/animes".toHttpUrl().newBuilder()
            filters.filterIsInstance<GenreFilter>().firstOrNull()?.selectedSlug()?.let {
                builder.addQueryParameter("genero", it)
            }
            filters.filterIsInstance<YearFilter>().firstOrNull()?.selectedOrNull()?.let {
                builder.addQueryParameter("fecha", it)
            }
            filters.filterIsInstance<LetterFilter>().firstOrNull()?.selectedSlug()?.let {
                builder.addQueryParameter("letra", it)
            }
            builder.addQueryParameter("p", page.toString())
            builder.build().toString()
        }

        return fetchCatalogue(url, page)
    }

    private suspend fun fetchCatalogue(url: String, page: Int): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = document.select("a[href*='/anime/']:has(div.series)").mapNotNull { anchor ->
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            if (!href.startsWith("http")) return@mapNotNull null

            val title = anchor.selectFirst(".seriedetails h2, .seriedetails h3")?.text()?.trim()
            if (title.isNullOrBlank()) return@mapNotNull null

            SAnime.create().apply {
                this.title = title
                this.url = href.removePrefix(baseUrl)
                thumbnail_url = anchor.selectFirst(".serieimg img")?.let { image ->
                    image.absUrl("src").ifBlank { image.attr("src") }
                }?.takeUnless { it.isBlank() || it.contains("capblank") || it.endsWith("/img/anime.png") }
            }
        }.distinctBy(SAnime::url)

        val hasNextPage = document.select("ul.pagination li.page-item a.page-link")
            .any { it.text().trim() == "${page + 1}" }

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
                document.selectFirst("div.col-lg-9 h1, h1.h2, h1")?.text()?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?.let { title = it }

                document.selectFirst("meta[property=og:image]")?.attr("content")
                    ?.takeIf(String::isNotBlank)
                    ?.let { thumbnail_url = it }

                val synopsis = document.select("p.opacity-75")
                    .maxByOrNull { it.text().length }
                    ?.text()
                    ?.trim()
                if (!synopsis.isNullOrBlank()) description = synopsis

                genre = document.select("a[href*='/genero/']")
                    .map { it.text().trim() }
                    .filter(String::isNotBlank)
                    .distinct()
                    .joinToString(", ")
                    .ifBlank { null }

                status = if (document.text().contains("Finalizado", ignoreCase = true)) {
                    SAnime.COMPLETED
                } else {
                    SAnime.ONGOING
                }
            }
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) {
            document.select("a[href*='/ver/']")
                .filter { it.selectFirst(".cap-layout") != null }
                .mapNotNull { anchor ->
                    val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
                    if (href.isBlank()) return@mapNotNull null

                    val label = anchor.selectFirst(".cap-layout span")?.text()?.trim().orEmpty()
                    val number = EPISODE_NUMBER_REGEX.find(href)?.groupValues?.get(1)?.toFloatOrNull()
                        ?: EPISODE_LABEL_REGEX.find(label)?.groupValues?.get(1)?.toFloatOrNull()
                        ?: 0f

                    SEpisode.create().apply {
                        url = href.removePrefix(baseUrl)
                        name = label.substringAfterLast(" - ").trim()
                            .ifBlank { "Episodio ${number.toInt()}" }
                        episode_number = number
                        date_upload = 0L
                    }
                }
                .distinctBy(SEpisode::url)
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    // ============================== Servidores y vídeos ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = baseUrl + episode.url
        val document = client.get(episodeUrl).useAsJsoup()

        val hosters = document.select("a.play-video[data-player]")
            .mapNotNull { anchor ->
                val player = decodePlayer(anchor.attr("data-player")) ?: return@mapNotNull null
                Hoster(
                    hosterUrl = player,
                    hosterName = anchor.text().trim().ifBlank { "Servidor" },
                    internalData = episodeUrl,
                )
            }
            .distinctBy(Hoster::hosterUrl)

        val preferred = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_AUTO).orEmpty()
        if (preferred.isBlank()) return hosters

        // Move the chosen server to the front; preserve the site's order for all others.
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

        val referer = hoster.internalData.ifBlank { "$baseUrl/" }
        val host = url.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
        val prefix = "Latanime · ${hoster.hosterName} - "
        val requestHeaders = headers.newBuilder().set("Referer", referer).build()

        val videos = runCatching {
            when {
                host.contains("filemoon") || host.contains("fviplions") ->
                    filemoon.videosFromUrl(url, prefix, requestHeaders, referer)

                host.contains("voe") -> voe.videosFromUrl(url, prefix)
                host.contains("mp4upload") -> mp4upload.videosFromUrl(url, requestHeaders, prefix)
                host.contains("uqload") -> uqload.videosFromUrl(url, prefix)
                host.contains("lulu") -> lulu.videosFromUrl(url, prefix)
                host.contains("mxdrop") || host.contains("mixdrop") ->
                    mixdrop.videosFromUrl(url, prefix = prefix, referer = referer)

                host.contains("mega.nz") || host.contains("mega.co.nz") ->
                    mega.videosFromUrl(url, prefix)

                host.contains("dood") || host.contains("dsvplay") || host.contains("ds2play") ->
                    dood.videoFromUrl(url, prefix)?.let(::listOf) ?: emptyList()

                else -> emptyList()
            }
        }.getOrElse { emptyList() }

        if (videos.isNotEmpty()) return videos

        return runCatching {
            universal.videosFromUrl(url, requestHeaders, prefix = prefix)
        }.getOrElse { emptyList() }
    }

    private fun decodePlayer(value: String): String? {
        val raw = value.trim()
        if (raw.isEmpty()) return null
        if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) return raw

        return runCatching {
            String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull()?.takeIf { it.startsWith("http") }
    }

    private fun AnimeFilter.Select<String>.selectedOrNull(): String? = values.getOrNull(state)?.takeIf { it != "Todos" }

    private fun LetterFilter.selectedSlug(): String? = selectedOrNull()?.let {
        if (it == "0-9") "09" else it
    }

    private val filemoon by lazy { FilemoonExtractor(client) }
    private val voe by lazy { VoeExtractor(client, headers) }
    private val mp4upload by lazy { Mp4uploadExtractor(client) }
    private val uqload by lazy { UqloadExtractor(client) }
    private val lulu by lazy { LuluExtractor(client, headers) }
    private val mixdrop by lazy { MixDropExtractor(client) }
    private val mega by lazy { MegaExtractor(client, headers) }
    private val dood by lazy { DoodExtractor(client) }
    private val universal by lazy { UniversalExtractor(client) }

    private companion object {
        const val PREF_SERVER_KEY = "preferred_server"
        const val PREF_SERVER_AUTO = ""

        val SERVER_NAMES = arrayOf(
            "Automático (orden del sitio)",
            "Dood",
            "Filemoon",
            "Lulu",
            "Mega",
            "MixDrop",
            "MP4Upload",
            "Uqload",
            "VOE",
        )
        val SERVER_VALUES = arrayOf(
            PREF_SERVER_AUTO,
            "dood",
            "filemoon",
            "lulu",
            "mega",
            "mixdrop",
            "mp4upload",
            "uqload",
            "voe",
        )
        val SERVER_ALIASES = mapOf(
            "dood" to listOf("dood", "dsvplay", "ds2play"),
            "filemoon" to listOf("filemoon", "fviplions"),
            "lulu" to listOf("lulu"),
            "mega" to listOf("mega.nz", "mega.co.nz"),
            "mixdrop" to listOf("mixdrop", "mxdrop"),
            "mp4upload" to listOf("mp4upload"),
            "uqload" to listOf("uqload"),
            "voe" to listOf("voe", "tubelessceliolymph"),
        )

        val EPISODE_NUMBER_REGEX = Regex("""-episodio-(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        val EPISODE_LABEL_REGEX = Regex("""(?:cap[ií]tulo|episodio|pel[ií]cula)\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)

        val GENRE_LABELS = arrayOf(
            "Todos",
            "Acción",
            "Artes Marciales",
            "Aventura",
            "Blu-ray",
            "Carreras",
            "Castellano",
            "Ciencia Ficción",
            "Comedia",
            "Cyberpunk",
            "Dementia",
            "Demonios",
            "Deportes",
            "Donghua",
            "Drama",
            "Ecchi",
            "Escolares",
            "Espacial",
            "Fantasía",
            "Gore",
            "Harem",
            "Historia paralela",
            "Histórico",
            "Horror",
            "Isekai",
            "Josei",
            "Latino",
            "Lucha",
            "Magia",
            "Mecha",
            "Militar",
            "Misterio",
            "Monogatari",
            "Música",
            "Parodias",
            "Policía",
            "Psicológico",
            "Recuerdos de la vida",
            "Romance",
            "Samurai",
            "Seinen",
            "Shojo",
            "Shonen",
            "Sobrenatural",
            "Suspenso",
            "Vampiros",
            "Yaoi",
            "Yuri",
        )

        val GENRE_SLUGS = arrayOf(
            "",
            "accion",
            "artes-marciales",
            "aventura",
            "blu-ray",
            "carreras",
            "castellano",
            "ciencia-ficcion",
            "comedia",
            "cyberpunk",
            "dementia",
            "demonios",
            "deportes",
            "donghua",
            "drama",
            "ecchi",
            "escolares",
            "espacial",
            "fantasia",
            "gore",
            "harem",
            "historia-paralela",
            "historico",
            "horror",
            "isekai",
            "josei",
            "latino",
            "lucha",
            "magia",
            "mecha",
            "militar",
            "misterio",
            "monogatari",
            "musica",
            "parodias",
            "policia",
            "psicologico",
            "recuerdos-de-la-vida",
            "romance",
            "samurai",
            "seinen",
            "shojo",
            "shonen",
            "sobrenatural",
            "suspenso",
            "vampiros",
            "yaoi",
            "yuri",
        )

        val YEARS = arrayOf("Todos") + (2026 downTo 1980).map { it.toString() }.toTypedArray()

        val LETTERS = arrayOf("Todos", "0-9") + ('A'..'Z').map { it.toString() }.toTypedArray()
    }

    private class GenreFilter : AnimeFilter.Select<String>("Género", GENRE_LABELS) {
        fun selectedSlug(): String? = GENRE_SLUGS.getOrNull(state)?.takeIf(String::isNotBlank)
    }

    private class YearFilter : AnimeFilter.Select<String>("Año", YEARS)

    private class LetterFilter : AnimeFilter.Select<String>("Letra", LETTERS)
}
