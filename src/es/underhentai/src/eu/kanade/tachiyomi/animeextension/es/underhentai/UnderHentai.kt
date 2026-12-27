package eu.kanade.tachiyomi.animeextension.es.underhentai

import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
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
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale

@Source
abstract class UnderHentai : AniSource() {

    override val supportsLatest = true

    override fun headersBuilder() = super.headersBuilder()
        .set("Referer", "$baseUrl/")

    // ============================== Catálogo ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.get(pageUrl("/index/", page = page)).useAsJsoup()
        return AnimesPage(parseAnimeCards(document), hasNextPage(document))
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.get(pageUrl("/", page = page)).useAsJsoup()
        return AnimesPage(parseAnimeCards(document), hasNextPage(document))
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Los filtros se aplican al explorar el catálogo"),
        GenreFilter(),
    )

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val genre = filters.filterIsInstance<GenreFilter>().firstOrNull()?.selectedSlug()
        val document = when {
            !genre.isNullOrBlank() -> client.get(pageUrl("/genre/$genre/", page = page)).useAsJsoup()
            query.isBlank() -> return getPopularAnime(page)
            else -> client.get(pageUrl("/", page = page, query = query.trim())).useAsJsoup()
        }
        return AnimesPage(parseAnimeCards(document), hasNextPage(document))
    }

    private fun pageUrl(path: String, page: Int = 1, query: String? = null): String {
        val urlPath = if (page > 1) {
            if (path == "/") "/page/$page/" else "${path.trimEnd('/')}/page/$page/"
        } else {
            path
        }
        return baseUrl.toHttpUrl().newBuilder()
            .encodedPath(urlPath)
            .addQueryParameter("hl", "es")
            .apply {
                if (!query.isNullOrBlank()) addQueryParameter("s", query.trim())
            }
            .build()
            .toString()
    }

    private fun hasNextPage(document: Document): Boolean = document.selectFirst("a.next.page-numbers, a[rel=next]") != null

    private fun parseAnimeCards(document: Document): List<SAnime> = document
        .select("article.post-card")
        .mapNotNull { card ->
            val href = card.selectFirst("a[href]")?.attr("href")?.trim().orEmpty()
            if (!href.startsWith("/") || NON_SERIES_PATHS.any(href::startsWith)) return@mapNotNull null

            val title = card.selectFirst("h3")?.text()?.trim()?.takeIf(String::isNotBlank)
                ?: return@mapNotNull null

            SAnime.create().apply {
                url = href.substringBefore('?')
                this.title = title
                thumbnail_url = card.selectFirst("img.img-d.img-p")?.getImageUrl().orEmpty()
            }
        }
        .distinctBy(SAnime::url)

    // ============================== Detalles y episodios ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val document = client.get(baseUrl + anime.url).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) anime.apply { parseDetails(document) } else anime,
            episodes = if (fetchEpisodes) parseEpisodes(document) else episodes,
        )
    }

    private fun SAnime.parseDetails(document: Document) {
        document.selectFirst("main .section-header h1")?.text()?.trim()
            ?.takeIf(String::isNotBlank)?.let { title = it }

        val altTitle = document.selectFirst("main .section-header p.text-muted")?.text()?.trim().orEmpty()
        thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf(String::isNotBlank)
            ?: document.selectFirst("main img.img-d.img-p")?.getImageUrl()
            ?: thumbnail_url

        genre = document.select("main a[href^='/genre/']").eachText()
            .map(String::trim)
            .filter(String::isNotBlank)
            .distinct()
            .joinToString(", ")
            .ifBlank { genre }

        val synopsis = document.selectFirst("main .row-desc")?.text()?.trim()
            ?.removePrefix("Sinopsis")?.removePrefix("Synopsis")?.trim().orEmpty()
        val metadata = document.select("main .meta-grid .grid-row").mapNotNull { row ->
            val label = row.selectFirst(".row-label")?.text()?.trim().orEmpty()
            val value = row.selectFirst(".row-value")?.text()?.trim().orEmpty()
            if (label.isBlank() || value.isBlank()) null else "$label: $value"
        }
        description = buildString {
            if (altTitle.isNotBlank()) append(altTitle).append("\n\n")
            if (synopsis.isNotBlank()) append(synopsis)
            if (metadata.isNotEmpty()) {
                if (isNotBlank()) append("\n\n")
                append(metadata.joinToString("\n"))
            }
        }.ifBlank { description }

        val statusValue = document.select("main .meta-grid .grid-row")
            .firstOrNull { row ->
                val label = row.selectFirst(".row-label")?.text().orEmpty()
                label.contains("Finalizado", true) || label.equals("Ended", true)
            }
            ?.selectFirst(".row-value")?.text().orEmpty()
        status = when {
            statusValue.contains("emisi", true) || statusValue.contains("ongoing", true) -> SAnime.ONGOING
            statusValue.isNotBlank() -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
    }

    private fun parseEpisodes(document: Document): List<SEpisode> = document
        .select("main .ep-list .ep-box")
        .flatMap { box ->
            val epTitle = box.selectFirst(".ep-header")?.text()?.trim().orEmpty()
            val number = EPISODE_NUMBER_REGEX.find(epTitle)?.groupValues?.get(1)?.toFloatOrNull() ?: 0F

            box.select(".variant-actions").mapNotNull { actions ->
                val watch = actions.selectFirst("a[href*='/watch/']") ?: return@mapNotNull null
                val url = watch.attr("href").takeIf(String::isNotBlank)
                    ?.let { baseUrl.toHttpUrl().resolve(it)?.toString() }
                    ?.removePrefix(baseUrl) ?: return@mapNotNull null

                val meta = actions.previousElementSibling()?.takeIf { "variant-meta" in it.classNames() }
                val variant = meta?.previousElementSibling()?.takeIf { "variant-header" in it.classNames() }
                val language = subtitleLanguage(meta)
                val badge = variant?.selectFirst(".variant-badge")?.text()?.trim().orEmpty()
                val suffix = listOfNotNull(language, badge.takeIf(String::isNotBlank)).joinToString(" · ")

                SEpisode.create().apply {
                    this.url = url
                    name = if (suffix.isBlank()) epTitle else "$epTitle [$suffix]"
                    episode_number = number
                }
            }
        }
        .distinctBy(SEpisode::url)
        .sortedWith(compareBy(SEpisode::episode_number, SEpisode::url))

    private fun subtitleLanguage(meta: Element?): String {
        val subs = meta?.select(".meta-item")
            ?.firstOrNull { it.selectFirst(".meta-label")?.text()?.contains("subt", true) == true }
            ?.selectFirst(".meta-value")?.text()?.trim().orEmpty()
        return when {
            subs.isBlank() || subs.contains("ningun", true) || subs.contains("none", true) -> "Raw"
            subs.contains("españ", true) || subs.contains("espan", true) || subs.contains("spanish", true) -> "Español"
            subs.contains("ingl", true) || subs.contains("english", true) -> "Inglés"
            else -> subs
        }
    }

    // ============================== Servidores y vídeos ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = baseUrl + episode.url
        val document = client.get(episodeUrl).useAsJsoup()
        val tabNames = document.select(".server-section a.label:not(.label-locked)[data-bs-target]")
            .associate { link ->
                link.attr("data-bs-target").trimStart('#') to link.text().trim()
            }

        return document.select(".tab-content .tab-pane iframe[src], .tab-content .tab-pane iframe[data-src]")
            .mapNotNull { iframe ->
                val raw = iframe.attr("src").ifBlank { iframe.attr("data-src") }.trim()
                val url = raw.takeIf(String::isNotBlank)
                    ?.let { baseUrl.toHttpUrl().resolve(it)?.toString() } ?: return@mapNotNull null
                val paneId = iframe.parent()?.id().orEmpty()

                Hoster(
                    hosterUrl = url,
                    hosterName = tabNames[paneId]?.takeIf(String::isNotBlank) ?: serverForHost(url),
                    internalData = episodeUrl,
                )
            }
            .distinctBy(Hoster::hosterUrl)
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        if (!url.startsWith("http", true)) return emptyList()

        val referer = hoster.internalData.ifBlank { "$baseUrl/" }
        val host = url.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
        val prefix = "UnderHentai · ${hoster.hosterName} - "
        val videoHeaders = headers.newBuilder().set("Referer", referer).build()

        return runCatching {
            when {
                host.contains("lulu") -> luluExtractor.videosFromUrl(url, prefix)
                url.substringBefore('?').endsWith(".m3u8", true) ||
                    url.substringBefore('?').endsWith(".mp4", true) ->
                    listOf(
                        Video(
                            videoUrl = url,
                            videoTitle = prefix.trimEnd(' ', '-'),
                            headers = videoHeaders,
                        ),
                    )
                else -> universalExtractor.videosFromUrl(url, videoHeaders, prefix = prefix)
            }
        }.getOrElse { emptyList() }
            .distinctBy(Video::videoUrl)
    }

    private fun serverForHost(url: String): String {
        val host = url.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
        return when {
            host.contains("lulu") -> "LuluStream"
            host.isBlank() -> "UnderHentai"
            else -> host.substringBefore('.').replaceFirstChar { it.uppercase(Locale.ROOT) }
        }
    }

    private fun Element.getImageUrl(): String? {
        val image = if (tagName() == "img") this else selectFirst("img") ?: return null
        return listOf("src", "data-src", "data-lazy-src")
            .firstNotNullOfOrNull { attr ->
                image.attr(attr).takeIf(String::isNotBlank)
                    ?.let { baseUrl.toHttpUrl().resolve(it)?.toString() }
            }
            ?.let { url ->
                val parsed = url.toHttpUrlOrNull()
                if (parsed?.queryParameter("w") != null) {
                    parsed.newBuilder().setQueryParameter("w", "525").build().toString()
                } else {
                    url
                }
            }
    }

    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    private companion object {
        val NON_SERIES_PATHS = listOf("/genre/", "/watch/", "/page/", "/index/", "/login", "/search")
        val EPISODE_NUMBER_REGEX = Regex("""(\d+)""")

        val GENRE_LABELS = arrayOf(
            "Todos",
            "Ahegao",
            "Anal",
            "BDSM",
            "Tetas Grandes",
            "Sexo Oral",
            "Sumisión",
            "Paizuri",
            "Comedia",
            "Piel Oscura",
            "Demonios",
            "Elfas",
            "Fantasía",
            "Footjob",
            "Futanari",
            "Orgías",
            "Handjob",
            "Harén",
            "Embarazo",
            "Incesto",
            "Expansión Corporal",
            "Lactancia",
            "Loli",
            "Sirvientas",
            "Masturbación",
            "Maduras",
            "Control Mental",
            "Acoso",
            "Netorare",
            "Netori",
            "Enfermeras",
            "Secretarias",
            "Sexo en Público",
            "Romance",
            "Violación",
            "Colegialas",
            "Scat",
            "Juguetes Sexuales",
            "Shota",
            "Súcubos",
            "Profesoras",
            "Tentáculos",
            "Vírgenes",
            "Lluvia Dorada",
            "Yuri",
        )

        val GENRE_VALUES = arrayOf(
            "",
            "ahegao",
            "anal",
            "bdsm",
            "big-boobs",
            "blowjob",
            "bondage",
            "boob-job",
            "comedy",
            "dark-skin",
            "demon",
            "elf",
            "fantasy",
            "footjob",
            "futanari",
            "gangbang",
            "handjob",
            "harem",
            "impregnation",
            "incest",
            "inflation",
            "lactation",
            "loli",
            "maid",
            "masturbation",
            "milf",
            "mind-control",
            "molestation",
            "netorare",
            "netori",
            "nurse",
            "office-lady",
            "public-sex",
            "romance",
            "rape",
            "schoolgirl",
            "scat",
            "sex-toys",
            "shota",
            "succubus",
            "teacher",
            "tentacle",
            "virgin",
            "watersports",
            "yuri",
        )

        private class GenreFilter : AnimeFilter.Select<String>("Género", GENRE_LABELS) {
            fun selectedSlug(): String? = GENRE_VALUES.getOrNull(state)?.takeIf(String::isNotBlank)
        }
    }
}
