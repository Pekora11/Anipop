package eu.kanade.tachiyomi.animeextension.es.poseidonhd2anipop

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import uy.kohesive.injekt.injectLazy
import java.util.Locale

@Source
abstract class PoseidonHD2 :
    AniSource(),
    ConfigurableAnimeSource {

    private val preferences: SharedPreferences by getPreferencesLazy()

    private val json: Json by injectLazy()

    private val voe by lazy { VoeExtractor(client, headers) }
    private val dood by lazy { DoodExtractor(client) }
    private val streamWish by lazy { StreamWishExtractor(client, headers) }
    private val filemoon by lazy { FilemoonExtractor(client) }
    private val vidhide by lazy { VidHideExtractor(client, headers) }
    private val universal by lazy { UniversalExtractor(client) }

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

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchCatalogue("$baseUrl/peliculas${pageSuffix(page)}", page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchCatalogue("$baseUrl/series/estrenos${pageSuffix(page)}", page)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Los filtros solo se aplican si la búsqueda está vacía"),
        TypeFilter(),
        CategoryFilter(),
        GenreFilter(),
    )

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val search = query.trim()
        if (search.isNotEmpty()) {
            val url = "$baseUrl/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", search)
                .addQueryParameter("page", page.toString())
                .build()
                .toString()
            return fetchCatalogue(url, page)
        }

        val type = filters.filterIsInstance<TypeFilter>().firstOrNull()?.selectedSlug() ?: "peliculas"
        val category = filters.filterIsInstance<CategoryFilter>().firstOrNull()?.selectedSlug().orEmpty()
        val genre = filters.filterIsInstance<GenreFilter>().firstOrNull()?.selectedSlug()

        val path = when {
            type == "peliculas" && genre != null -> "genero/$genre"
            category.isNotEmpty() -> "$type/$category"
            else -> type
        }

        return fetchCatalogue("$baseUrl/$path${pageSuffix(page)}", page)
    }

    private fun pageSuffix(page: Int): String = if (page <= 1) "" else "/page/$page"

    private suspend fun fetchCatalogue(url: String, page: Int): AnimesPage {
        val props = fetchPageProps(url) ?: return AnimesPage(emptyList(), false)
        val items = props.arrayOrNull("movies") ?: JsonArray(emptyList())

        val animes = items.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val slug = item.obj("url")?.str("slug") ?: return@mapNotNull null
            val path = animePath(slug) ?: return@mapNotNull null
            val title = item.obj("titles")?.str("name") ?: return@mapNotNull null

            SAnime.create().apply {
                this.title = title
                this.url = path
                thumbnail_url = item.obj("images")?.str("poster")
            }
        }.distinctBy(SAnime::url)

        val totalPages = props.int("pages") ?: 1
        return AnimesPage(animes, page < totalPages)
    }

    // ============================== Detalle y episodios ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val props = fetchPageProps(anime.url)
        val isMovie = anime.url.startsWith("/pelicula/")
        val node = props?.obj(if (isMovie) "thisMovie" else "thisSerie")

        val updatedAnime = if (fetchDetails && node != null) {
            anime.apply {
                node.obj("titles")?.str("name")?.let { title = it }
                node.obj("images")?.str("poster")?.let { thumbnail_url = it }
                node.str("overview")?.let { description = it }
                node.arrayOrNull("genres")?.let { genres ->
                    genre = genres.mapNotNull { genreElement ->
                        (genreElement as? JsonObject)?.str("name")
                    }.joinToString(", ").takeIf { it.isNotBlank() }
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
                        url = anime.url
                        date_upload = 0L
                    },
                )
            } else {
                parseEpisodes(node)
            }
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun parseEpisodes(node: JsonObject?): List<SEpisode> {
        val seasons = node?.arrayOrNull("seasons") ?: return emptyList()
        val episodes = mutableListOf<SEpisode>()
        var counter = 0

        val sortedSeasons = seasons.mapNotNull { it as? JsonObject }
            .sortedBy { it.int("number") ?: 0 }

        for (season in sortedSeasons) {
            val seasonNumber = season.int("number") ?: 0
            val seasonEpisodes = season.arrayOrNull("episodes") ?: continue
            val sortedEpisodes = seasonEpisodes.mapNotNull { it as? JsonObject }
                .sortedBy { it.int("number") ?: 0 }

            for (episode in sortedEpisodes) {
                val slug = episode.obj("url")?.str("slug") ?: continue
                val path = episodePath(slug) ?: continue
                val episodeNumber = episode.int("number") ?: 0
                val episodeTitle = episode.str("title")
                counter++

                episodes += SEpisode.create().apply {
                    url = path
                    name = episodeTitle ?: "Temporada $seasonNumber - Episodio $episodeNumber"
                    episode_number = counter.toFloat()
                    date_upload = 0L
                }
            }
        }

        return episodes.distinctBy(SEpisode::url)
    }

    // ============================== Servidores y vídeos ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val pageUrl = baseUrl + episode.url
        val props = fetchPageProps(episode.url) ?: return emptyList()
        val node = props.obj("episode") ?: props.obj("thisMovie") ?: return emptyList()
        val videos = node.obj("videos") ?: return emptyList()

        val hosters = mutableListOf<Hoster>()
        for ((key, language) in LANGUAGES) {
            val entries = videos.arrayOrNull(key) ?: continue
            for (element in entries) {
                val entry = element as? JsonObject ?: continue
                val url = entry.str("result") ?: continue
                val server = serverName(entry.str("cyberlocker") ?: "Servidor")
                val quality = entry.str("quality") ?: "HD"

                hosters += Hoster(
                    hosterUrl = url,
                    hosterName = "$language - $server - $quality",
                    internalData = pageUrl,
                )
            }
        }

        val distinct = hosters.distinctBy(Hoster::hosterUrl)
        val preferred = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_AUTO).orEmpty()
        if (preferred.isBlank()) return distinct

        return distinct.sortedBy { hoster ->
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
        val playerUrl = hoster.hosterUrl
        if (!playerUrl.startsWith("http")) return emptyList()

        val referer = hoster.internalData.ifBlank { "$baseUrl/" }
        val pageHeaders = headers.newBuilder().set("Referer", referer).build()
        val embedUrl = resolveEmbedUrl(playerUrl, pageHeaders) ?: return emptyList()
        val host = embedUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
        val prefix = hoster.hosterName

        return runCatching {
            when {
                host.contains("voe") -> voe.videosFromUrl(embedUrl, "$prefix - ")

                host.contains("dood") || host.contains("doo.lat") ||
                    host.contains("dsvplay") || host.contains("ds2play") ->
                    dood.videosFromUrl(embedUrl, "$prefix - ")

                host.contains("streamwish") || host.contains("strwish") || host.contains("swish") ||
                    host.contains("wishembed") || host.contains("sfastwish") ->
                    streamWish.videosFromUrl(embedUrl, "$prefix - ")

                host.contains("filemoon") || host.contains("fviplions") ->
                    filemoon.videosFromUrl(embedUrl, "$prefix - ", pageHeaders, referer)

                host.contains("vidhide") || host.contains("hglink") || host.contains("dhtpre") ->
                    vidhide.videosFromUrl(embedUrl) { quality -> "$prefix - $quality" }

                else -> universal.videosFromUrl(embedUrl, pageHeaders, prefix = prefix)
            }
        }.getOrElse { emptyList() }
    }

    private suspend fun resolveEmbedUrl(playerUrl: String, requestHeaders: okhttp3.Headers): String? {
        val body = runCatching {
            client.get(playerUrl, requestHeaders, ensureSuccess = false).use { it.body.string() }
        }.getOrNull() ?: return null

        PLAYER_URL_REGEX.find(body)?.groupValues?.getOrNull(1)?.takeIf { it.startsWith("http") }
            ?.let { return it }

        return playerUrl
    }

    // ============================== Datos de página ==============================

    private suspend fun fetchPageProps(pathOrUrl: String): JsonObject? {
        val url = if (pathOrUrl.startsWith("http")) pathOrUrl else baseUrl + pathOrUrl
        val document = runCatching { client.get(url).useAsJsoup() }.getOrNull() ?: return null
        val raw = document.selectFirst("script#__NEXT_DATA__")?.data() ?: return null
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        return root.obj("props")?.obj("pageProps")
    }

    private fun animePath(slug: String): String? {
        val parts = slug.split("/").filter(String::isNotEmpty)
        if (parts.size < 3) return null
        return when (parts[0]) {
            "movies" -> "/pelicula/${parts[1]}/${parts[2]}"
            "series" -> "/serie/${parts[1]}/${parts[2]}"
            else -> null
        }
    }

    private fun episodePath(slug: String): String? {
        val parts = slug.split("/").filter(String::isNotEmpty)
        if (parts.size < 7 || parts[0] != "series") return null
        // series/<id>/<name>/seasons/<season>/episodes/<episode>
        val season = parts[4]
        val episode = parts[6]
        return "/serie/${parts[1]}/${parts[2]}/temporada/$season/episodio/$episode"
    }

    private fun serverName(raw: String): String = when (raw.lowercase(Locale.ROOT)) {
        "voesx", "voe" -> "Voe"
        "doodstream" -> "Doodstream"
        "streamwish" -> "StreamWish"
        "vidhide" -> "VidHide"
        "filemoon" -> "Filemoon"
        "netu" -> "Netu"
        else -> raw.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
    }

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.arrayOrNull(key: String): JsonArray? = this[key] as? JsonArray

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

    private class TypeFilter :
        AnimeFilter.Select<String>(
            "Tipo de contenido",
            arrayOf("Películas", "Series"),
        ) {
        fun selectedSlug(): String = if (state == 1) "series" else "peliculas"
    }

    private class CategoryFilter :
        AnimeFilter.Select<String>(
            "Categoría",
            arrayOf("Populares", "Estrenos", "Tendencias del día", "Tendencias de la semana"),
        ) {
        fun selectedSlug(): String = CATEGORY_SLUGS.getOrNull(state).orEmpty()
    }

    private class GenreFilter : AnimeFilter.Select<String>("Género (solo películas)", GENRE_LABELS) {
        fun selectedSlug(): String? = GENRE_SLUGS.getOrNull(state)?.takeIf { it.isNotBlank() }
    }

    private companion object {
        const val PREF_SERVER_KEY = "preferred_server"
        const val PREF_SERVER_AUTO = ""

        val SERVER_NAMES = listOf(
            "Automático (orden del sitio)",
            "Voe",
            "Doodstream",
            "StreamWish",
            "Filemoon",
            "VidHide",
        )
        val SERVER_VALUES = listOf(
            PREF_SERVER_AUTO,
            "voe",
            "dood",
            "streamwish",
            "filemoon",
            "vidhide",
        )
        val SERVER_ALIASES = mapOf(
            "voe" to listOf("voe"),
            "dood" to listOf("dood", "doo.lat", "dsvplay", "ds2play"),
            "streamwish" to listOf("streamwish", "strwish", "swish", "wishembed", "sfastwish"),
            "filemoon" to listOf("filemoon", "fviplions"),
            "vidhide" to listOf("vidhide", "hglink", "dhtpre"),
        )

        val LANGUAGES = listOf(
            "latino" to "Latino",
            "spanish" to "Español",
            "english" to "Inglés",
        )

        val CATEGORY_SLUGS = arrayOf("", "estrenos", "tendencias/dia", "tendencias/semana")

        val GENRE_LABELS = arrayOf(
            "Todos",
            "Acción",
            "Animación",
            "Aventura",
            "Ciencia ficción",
            "Crimen",
            "Drama",
            "Familia",
            "Fantasía",
            "Misterio",
            "Romance",
            "Suspense",
            "Terror",
        )

        val GENRE_SLUGS = arrayOf(
            "",
            "accion",
            "animacion",
            "aventura",
            "ciencia-ficcion",
            "crimen",
            "drama",
            "familia",
            "fantasia",
            "misterio",
            "romance",
            "suspense",
            "terror",
        )

        val PLAYER_URL_REGEX = Regex("""var\s+url\s*=\s*['"]([^'"]+)['"]""")
    }
}
