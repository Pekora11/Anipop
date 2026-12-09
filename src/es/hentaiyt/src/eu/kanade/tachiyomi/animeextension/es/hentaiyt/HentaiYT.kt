package eu.kanade.tachiyomi.animeextension.es.hentaiyt

import aniyomi.lib.burstcloudextractor.BurstCloudExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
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
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import uy.kohesive.injekt.injectLazy

@Source
abstract class HentaiYT : AniSource() {

    override val supportsLatest = true

    private val json: Json by injectLazy()
    private val burstCloud by lazy { BurstCloudExtractor(client) }
    private val mega by lazy { MegaExtractor(client, headers) }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val byse by lazy { ByseExtractor(client, json) }

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchAnimePage("/anime/", page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchAnimePage("/anime/", page)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Filtrar catálogo"),
        GenreFilter(),
        YearFilter(),
        OrderFilter(),
    )

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val builder = (if (query.isBlank()) "$baseUrl/anime/" else "$baseUrl/").toHttpUrl().newBuilder()
        query.trim().takeIf(String::isNotBlank)?.let { builder.addQueryParameter("s", it) }
        builder.addQueryParameter("paged", page.toString())

        val genre = filters.filterIsInstance<GenreFilter>().firstOrNull()?.selectedValue()
        if (!genre.isNullOrBlank()) builder.addQueryParameter("genero", genre)

        val year = filters.filterIsInstance<YearFilter>().firstOrNull()?.selectedValue()
        if (!year.isNullOrBlank()) builder.addQueryParameter("anio", year)

        val order = filters.filterIsInstance<OrderFilter>().firstOrNull()?.selectedValue()
        if (!order.isNullOrBlank()) builder.addQueryParameter("orden", order)

        return parseAnimePage(builder.build().toString(), page)
    }

    private fun AnimeFilter.Select<String>.selectedValue(): String? = values.getOrNull(state)
        ?.takeUnless { it == "Todos" }
        ?.let { value ->
            when (value) {
                "Tríos" -> "trios"
                "Más reciente" -> "reciente"
                "Año" -> "anio"
                "A–Z" -> "titulo"
                else -> value.lowercase()
            }
        }

    private suspend fun fetchAnimePage(path: String, page: Int): AnimesPage {
        val pagePath = if (page <= 1) path else path.trimEnd('/') + "/page/$page/"
        return parseAnimePage(baseUrl + pagePath, page)
    }

    private suspend fun parseAnimePage(url: String, page: Int): AnimesPage {
        val document = client.get(url).useAsJsoup()
        val animes = document.select("main article").mapNotNull { article ->
            val link = article.select("a[href]").firstOrNull { it.attr("href").contains("/anime/") } ?: return@mapNotNull null
            val href = link.absUrl("href").takeIf { it.startsWith(baseUrl) } ?: return@mapNotNull null
            val title = article.selectFirst("strong")?.text()?.trim()
                ?: link.selectFirst("strong")?.text()?.trim()
                ?: link.text().substringBefore("—").trim()
            if (title.isBlank()) return@mapNotNull null

            SAnime.create().apply {
                this.title = title
                this.url = href.removePrefix(baseUrl)
                thumbnail_url = article.selectFirst("img")?.let { img ->
                    img.absUrl("src").ifBlank { img.absUrl("data-src") }
                }
                description = article.text()
            }
        }.distinctBy(SAnime::url)
        val hasNextPage = document.selectFirst("main a[rel=next], main .pagination a.next, main a.next, main a[href*='/page/${page + 1}/']") != null
        return AnimesPage(animes, hasNextPage)
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val document = if (fetchDetails || fetchEpisodes) client.get(baseUrl + anime.url).useAsJsoup() else null
        val updatedAnime = if (!fetchDetails || document == null) {
            anime
        } else {
            anime.apply {
                title = document.selectFirst("main h1")?.text()?.trim()?.takeIf(String::isNotEmpty) ?: title
                description = document.selectFirst("main article p, main [class*=descripcion], main [class*=sinopsis]")?.text()?.trim() ?: description
                thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf(String::isNotBlank) ?: thumbnail_url
                genre = document.select("main a[href*='/genero/']").map { it.text().trim() }.filter(String::isNotBlank).distinct().joinToString(", ")
                status = if (document.select("main").text().contains("Finalizado", ignoreCase = true)) SAnime.COMPLETED else SAnime.ONGOING
            }
        }

        val episodeList = if (!fetchEpisodes || document == null) {
            episodes
        } else {
            document.select("main a[href*='/episodio/']")
                .mapNotNull { link ->
                    val href = link.absUrl("href")
                    val match = EPISODE_REGEX.find(href) ?: EPISODE_REGEX.find(link.text())
                    if (href.isBlank()) return@mapNotNull null
                    val number = match?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: 0f
                    SEpisode.create().apply {
                        name = "Episodio ${number.toInt()}"
                        url = href.removePrefix(baseUrl)
                        episode_number = number
                    }
                }
                .distinctBy(SEpisode::url)
        }

        return SAnimeUpdate(updatedAnime, episodeList)
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = baseUrl + episode.url
        val document = client.get(episodeUrl).useAsJsoup()
        val containerUrl = document.selectFirst("iframe[src*='container.php']")?.absUrl("src")
            ?: document.selectFirst("iframe[src]")?.absUrl("src")
            ?: return emptyList()
        // PlayHYT only includes its server buttons after the intro screen is opened.
        val playerUrl = containerUrl.toHttpUrl().newBuilder()
            .setQueryParameter("open", "1")
            .build()
        val player = client.get(playerUrl.toString()).useAsJsoup()
        return player.select("[data-player-url]").mapNotNull { server ->
            val url = server.attr("data-player-url").takeIf(String::isNotBlank) ?: return@mapNotNull null
            Hoster(
                hosterUrl = url,
                hosterName = server.attr("data-player-label").ifBlank { server.text().trim().ifBlank { "Servidor" } },
                internalData = episodeUrl,
            )
        }.distinctBy(Hoster::hosterUrl)
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        val host = url.toHttpUrl().host.lowercase()
        val prefix = "${hoster.hosterName} · "
        return when {
            host.contains("burstcloud") -> burstCloud.videoFromUrl(url, headers, hoster.hosterName, "HentaiYT · ")
            host == "mega.nz" || host == "mega.co.nz" -> mega.videosFromUrl(url, prefix)
            host.contains("bysesukior") || host.contains("byse") -> byse.videosFromUrl(url, "HentaiYT ·")
            else -> resolveExternalPlayer(url, hoster.internalData, prefix)
        }
    }

    private suspend fun resolveExternalPlayer(url: String, referer: String, prefix: String): List<Video> {
        val videoHeaders = headers.newBuilder().set("Referer", referer).build()
        val directUrl = if (url.substringBefore('?').endsWith(".m3u8", ignoreCase = true) || url.substringBefore('?').endsWith(".mp4", ignoreCase = true)) {
            url
        } else {
            val document = client.get(url, videoHeaders).useAsJsoup()
            document.selectFirst("video[src], source[src]")?.absUrl("src")
                ?.takeIf(String::isNotBlank)
                ?: HLS_URL_REGEX.find(document.html())?.value
                ?: MP4_URL_REGEX.find(document.html())?.value
        } ?: return listOf(Video(videoUrl = url, videoTitle = prefix, headers = videoHeaders))

        return if (directUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true)) {
            playlistUtils.extractFromHls(
                directUrl,
                referer = url,
                masterHeaders = videoHeaders,
                videoHeaders = videoHeaders,
                videoNameGen = { quality -> "$prefix$quality" },
            )
        } else {
            listOf(Video(videoUrl = directUrl, videoTitle = prefix, headers = videoHeaders))
        }
    }

    private companion object {
        val GENRES = arrayOf(
            "Todos",
            "Cosplay",
            "Elfas",
            "Escolar",
            "Esposas",
            "Grupal",
            "Harem",
            "Hentai",
            "Magia",
            "Milf",
            "Sirvientas",
            "Tetonas",
            "Tríos",
            "Videojuegos",
        )
        val YEARS = arrayOf("Todos") + (2027 downTo 2007).map(Int::toString).toTypedArray()
        val ORDERS = arrayOf("Más reciente", "Estrenos", "Año", "A–Z")

        val EPISODE_REGEX = Regex("(?:capitulo|episodio|cap[ií]tulo)[-/ ]*(\\d+(?:\\.\\d+)?)", RegexOption.IGNORE_CASE)
        val HLS_URL_REGEX = Regex("https?[^\\s\"'<>\\\\]+\\.m3u8(?:\\?[^\\s\"'<>\\\\]*)?", RegexOption.IGNORE_CASE)
        val MP4_URL_REGEX = Regex("https?[^\\s\"'<>\\\\]+\\.mp4(?:\\?[^\\s\"'<>\\\\]*)?", RegexOption.IGNORE_CASE)
    }

    private class GenreFilter : AnimeFilter.Select<String>("Género", GENRES)

    private class YearFilter : AnimeFilter.Select<String>("Año", YEARS)

    private class OrderFilter : AnimeFilter.Select<String>("Orden", ORDERS)
}
