package eu.kanade.tachiyomi.animeextension.es.latinohentai

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.pixeldrainextractor.PixelDrainExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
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
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class LatinoHentai :
    AniSource(),
    ConfigurableAnimeSource {

    private val preferences: SharedPreferences by getPreferencesLazy()

    override val supportsLatest = true

    override fun headersBuilder() = super.headersBuilder()
        .set("Referer", "$baseUrl/")

    // ============================== Preferencias ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_AUTO,
            title = "Servidor preferido",
            summary = "%s",
            entries = SERVER_LIST,
            entryValues = SERVER_LIST,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Calidad preferida",
            summary = "%s",
            entries = QUALITY_LIST,
            entryValues = QUALITY_LIST,
        )
    }

    // ============================== Catálogo ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.get("$baseUrl/hentai?page=$page").useAsJsoup()
        return AnimesPage(parseSeriesCards(document), hasNextPage(document, page))
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.get("$baseUrl/episodios?page=$page").useAsJsoup()
        val animes = document.select("a.chp-card.chp-ep-card[href*='/ver/']").mapNotNull { card ->
            val href = card.absUrl("href").takeIf { it.contains("/ver/") } ?: return@mapNotNull null
            val title = card.selectFirst("p.chp-card-title")?.text()?.trim()
                ?.takeIf(String::isNotBlank) ?: return@mapNotNull null

            SAnime.create().apply {
                url = seriesPathFromEpisode(href.removePrefix(baseUrl))
                this.title = title
                thumbnail_url = card.getImageUrl()
            }
        }.distinctBy(SAnime::url)

        return AnimesPage(animes, hasNextPage(document, page))
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Los filtros se aplican al explorar el catálogo"),
        GenreFilter(),
    )

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val genre = filters.filterIsInstance<GenreFilter>().firstOrNull()?.selected()
        if (!genre.isNullOrBlank()) {
            val document = client.get("$baseUrl/genero/$genre").useAsJsoup()
            return AnimesPage(parseSeriesCards(document), false)
        }

        if (query.isBlank()) return getPopularAnime(page)

        val url = "$baseUrl/buscar.php".toHttpUrl().newBuilder()
            .addQueryParameter("q", query.trim())
            .build()
            .toString()
        val document = client.get(url).useAsJsoup()

        val animes = document.select("a.lh-list-item[href*='/hentai/']").mapNotNull { item ->
            val href = item.absUrl("href").takeIf { it.contains("/hentai/") } ?: return@mapNotNull null
            val title = item.selectFirst("h3.lh-list-title")?.text()?.trim()
                ?.takeIf(String::isNotBlank) ?: return@mapNotNull null

            SAnime.create().apply {
                this.url = href.removePrefix(baseUrl)
                this.title = title
                thumbnail_url = item.getImageUrl()
                description = item.selectFirst("p.lh-list-desc")?.text()?.trim()
            }
        }.distinctBy(SAnime::url)

        // El buscador del sitio devuelve todos los resultados en una sola página.
        return AnimesPage(animes, false)
    }

    private fun parseSeriesCards(document: Document): List<SAnime> = document
        .select("a.chp-card[href*='/hentai/'], a.lh-card[href*='/hentai/'], a.pop-item[href*='/hentai/']")
        .mapNotNull { card ->
            val href = card.absUrl("href").takeIf { it.contains("/hentai/") } ?: return@mapNotNull null
            val title = card.selectFirst("p.chp-card-title, p.lh-card-title, p.pop-item-title")
                ?.text()?.trim()?.takeIf(String::isNotBlank) ?: return@mapNotNull null

            SAnime.create().apply {
                url = href.removePrefix(baseUrl)
                this.title = title
                thumbnail_url = card.getImageUrl()
            }
        }.distinctBy(SAnime::url)

    private fun hasNextPage(document: Document, page: Int): Boolean = document.selectFirst("a.chp-pager-next, a.lh-pager-next, a[rel=next]") != null ||
        document.select("a[href]")
            .mapNotNull { it.absUrl("href").toHttpUrlOrNull()?.queryParameter("page")?.toIntOrNull() }
            .any { it > page }

    // ============================== Detalles y episodios ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val (document, seriesPath) = loadSeriesDocument(anime.url)
        anime.url = seriesPath

        val updatedAnime = if (fetchDetails) anime.apply { parseDetails(document) } else anime
        val updatedEpisodes = if (fetchEpisodes) parseEpisodes(document, seriesPath) else episodes

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private suspend fun loadSeriesDocument(url: String): Pair<Document, String> {
        val candidates = linkedSeriesPaths(url).distinct()
        var lastError: Exception? = null

        for (candidate in candidates) {
            val document = runCatching { client.get(baseUrl + candidate).useAsJsoup() }
                .onFailure { lastError = it as? Exception ?: Exception(it) }
                .getOrNull()

            if (document?.selectFirst("h1.lh-chp-title") != null) return document to candidate
        }

        throw lastError ?: Exception("No se pudo cargar la ficha de '$url'")
    }

    private suspend fun linkedSeriesPaths(url: String): List<String> {
        val paths = mutableListOf<String>()
        val normalized = url.substringBefore('?').trim().trimEnd('/')

        paths += when {
            normalized.startsWith("http") -> normalized.toHttpUrlOrNull()
                ?.encodedPath?.trimStart('/')?.let { "/$it" }.orEmpty()
            normalized.startsWith("/") -> normalized
            else -> "/$normalized"
        }

        if (normalized.contains("/ver/")) {
            paths += seriesPathFromEpisode(normalized)

            val episodeDocument = runCatching {
                client.get(baseUrl + normalized).useAsJsoup()
            }.getOrNull()

            episodeDocument?.select("a[href*='/hentai/']")
                ?.mapNotNull { it.absUrl("href").takeIf(String::isNotBlank)?.removePrefix(baseUrl) }
                ?.let(paths::addAll)
        }

        return paths.filter { it.startsWith("/hentai/") }
            .ifEmpty { listOf("/hentai/${normalized.substringAfterLast('/')}") }
    }

    private fun SAnime.parseDetails(document: Document) {
        document.selectFirst("h1.lh-chp-title")?.text()
            ?.replace(TITLE_YEAR_REGEX, "")
            ?.trim()
            ?.takeIf(String::isNotBlank)
            ?.let { title = it }

        thumbnail_url = document.selectFirst("div.lh-chp-poster img")?.getImageUrl()
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf(String::isNotBlank)
            ?: thumbnail_url

        genre = (
            document.select("div.lh-chp-genrepills a").eachText() +
                document.select("ul.chp-ep-data li:contains(Géneros) a").eachText()
            )
            .map { it.trim() }
            .filter(String::isNotBlank)
            .distinct()
            .joinToString(", ")
            .ifBlank { genre }

        val synopsis = document.selectFirst("section.chp-card div.chp-card-body > p")?.text()?.trim().orEmpty()
        val extraInfo = buildString {
            if (synopsis.isNotBlank()) append(synopsis)
            document.select("ul.chp-ep-data li").forEach { item ->
                val label = item.selectFirst("span")?.text()?.trim().orEmpty()
                if (label.isBlank() || label == "Géneros") return@forEach
                val value = item.ownText().trim().ifBlank {
                    item.text().removePrefix(label).trim()
                }
                if (value.isNotBlank()) append("\n$label: $value")
            }
        }
        if (extraInfo.isNotBlank()) description = extraInfo

        val statusText = document.select("ul.chp-ep-data li")
            .firstOrNull { it.selectFirst("span")?.text()?.contains("Estado", true) == true }
            ?.text().orEmpty()
        status = when {
            statusText.contains("finaliz", true) -> SAnime.COMPLETED
            statusText.contains("emisi", true) || statusText.contains("próxim", true) -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
    }

    private fun parseEpisodes(document: Document, seriesPath: String): List<SEpisode> {
        val episodes = document.select("a.chp-ep-row-card[href*='/ver/']").mapNotNull { row ->
            val href = row.absUrl("href").takeIf { it.contains("/ver/") } ?: return@mapNotNull null
            val number = row.attr("data-ep-num").toFloatOrNull()
                ?: EPISODE_NUMBER_REGEX.find(href)?.groupValues?.get(1)?.toFloatOrNull()
                ?: 0F
            val title = row.selectFirst("strong")?.text()
                ?.replace(WHITESPACE_REGEX, " ")
                ?.trim()
                ?.takeIf(String::isNotBlank)
                ?: "Episodio ${number.toInt()}"

            SEpisode.create().apply {
                url = href.removePrefix(baseUrl)
                name = title
                episode_number = number
                date_upload = parseDate(row.selectFirst("em")?.text().orEmpty())
            }
        }

        return episodes.ifEmpty {
            listOf(
                SEpisode.create().apply {
                    url = seriesPath
                    name = "Película"
                    episode_number = 1F
                },
            )
        }
            .distinctBy(SEpisode::url)
            .sortedBy(SEpisode::episode_number)
    }

    // ============================== Servidores y vídeos ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = baseUrl + episode.url
        val document = client.get(episodeUrl).useAsJsoup()

        val hosters = document.select("button.chp-server.server-option-item[data-embed-url]")
            .mapNotNull { button ->
                val url = button.attr("data-embed-url").trim()
                    .takeIf { it.startsWith("http", true) } ?: return@mapNotNull null
                val name = button.selectFirst("span.chp-server-name")?.text()?.trim().orEmpty()
                val quality = button.selectFirst("span.chp-server-hd")?.text()?.trim().orEmpty()

                Hoster(
                    hosterUrl = url,
                    hosterName = listOf(name, quality).filter(String::isNotBlank).joinToString(" ")
                        .ifBlank { serverForHost(url.toHttpUrlOrNull()?.host.orEmpty()) },
                    internalData = episodeUrl,
                )
            }
            .distinctBy(Hoster::hosterUrl)

        val preferred = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_AUTO).orEmpty()
        if (preferred.isBlank() || preferred == PREF_SERVER_AUTO) return hosters

        return hosters.sortedBy { if (hosterMatches(it, preferred)) 0 else 1 }
    }

    private fun hosterMatches(hoster: Hoster, preferred: String): Boolean {
        val host = hoster.hosterUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
        val name = hoster.hosterName.lowercase(Locale.ROOT)
        val aliases = SERVER_ALIASES[preferred].orEmpty()
        return aliases.any { alias -> host.contains(alias) || name.contains(alias) }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        if (!url.startsWith("http", true)) return emptyList()

        val host = url.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
        val referer = hoster.internalData.ifBlank { "$baseUrl/" }
        val label = combinedLabel(hoster.hosterName, serverForHost(host))
        val videoHeaders = headers.newBuilder().set("Referer", referer).build()

        val videos = runCatching {
            when {
                url.substringBefore('?').endsWith(".m3u8", true) ||
                    url.substringBefore('?').endsWith(".mp4", true) -> directVideos(url, referer, label)

                isDoodHost(host) -> labelVideos(doodExtractor.videosFromUrl(url, label), label)
                host.contains("voe") -> labelVideos(voeExtractor.videosFromUrl(url, "Voe"), label)
                isStreamWishHost(host) -> labelVideos(
                    streamWishExtractor.videosFromUrl(url, "StreamWish"),
                    label,
                )
                isVidHideHost(host) -> labelVideos(
                    vidHideExtractor.videosFromUrl(url) { "VidHide - $it" },
                    label,
                )
                isFilemoonHost(host) -> labelVideos(
                    filemoonExtractor.videosFromUrl(
                        url,
                        prefix = "Filemoon",
                        headers = headers,
                        referer = referer,
                    ),
                    label,
                )
                isVidMolyHost(host) -> labelVideos(vidMolyExtractor.videosFromUrl(url, "VidMoly"), label)
                isStreamTapeHost(host) -> labelVideos(streamTapeExtractor.videosFromUrl(url, "StreamTape"), label)
                isMp4UploadHost(host) -> labelVideos(
                    mp4uploadExtractor.videosFromUrl(url, headers, prefix = "MP4Upload"),
                    label,
                )
                isYourUploadHost(host) -> labelVideos(
                    yourUploadExtractor.videoFromUrl(url, headers, prefix = "YourUpload"),
                    label,
                )
                isPixelDrainHost(host) -> labelVideos(
                    pixelDrainExtractor.videosFromUrl(url, prefix = "PixelDrain"),
                    label,
                )
                else -> labelVideos(
                    universalExtractor.videosFromUrl(url, videoHeaders, prefix = label),
                    label,
                )
            }
        }.getOrNull().orEmpty()

        return videos.distinctBy(Video::videoUrl).sortedForSource()
    }

    private fun List<Video>.sortedForSource(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT).orEmpty()
        val preferred = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_AUTO).orEmpty()
        val preferredRegex = if (preferred.isBlank() || preferred == PREF_SERVER_AUTO) {
            null
        } else {
            Regex("(?<![\\p{L}\\d])${Regex.escape(preferred)}(?![\\p{L}\\d])", RegexOption.IGNORE_CASE)
        }

        return sortedWith(
            compareBy(
                { if (quality.isNotBlank() && it.videoTitle.contains(quality, true)) 1 else 0 },
                { if (preferredRegex?.containsMatchIn(it.videoTitle) == true) 1 else 0 },
            ),
        ).reversed()
    }

    private fun labelVideos(videos: List<Video>, server: String): List<Video> = videos.map { video ->
        if (video.videoTitle.contains(server, ignoreCase = true)) {
            video
        } else {
            val quality = qualityOf(video.videoTitle) ?: qualityOf(video.videoUrl)
            val title = when {
                quality != null -> "$server - $quality"
                video.videoTitle.isNotBlank() -> "$server - ${video.videoTitle}"
                else -> server
            }
            video.copy(videoTitle = title)
        }
    }

    private fun combinedLabel(serverName: String, hostLabel: String): String {
        val name = serverName.trim()
        return when {
            name.isBlank() -> hostLabel
            hostLabel.isBlank() || name.equals(hostLabel, true) || name.contains(hostLabel, true) -> name
            else -> "$name ($hostLabel)"
        }
    }

    private fun serverForHost(host: String): String = when {
        "my3cloud" in host -> "My3Cloud"
        "myvidplay" in host -> "MyVidPlay"
        "playmogo" in host -> "PlayMogo"
        isDoodHost(host) -> "DoodStream"
        host.contains("voe") -> "Voe"
        isStreamWishHost(host) -> "StreamWish"
        isVidHideHost(host) -> "VidHide"
        isFilemoonHost(host) -> "Filemoon"
        isVidMolyHost(host) -> "VidMoly"
        isStreamTapeHost(host) -> "StreamTape"
        isMp4UploadHost(host) -> "MP4Upload"
        isYourUploadHost(host) -> "YourUpload"
        isPixelDrainHost(host) -> "PixelDrain"
        host.isBlank() -> "LatinoHentai"
        else -> host.substringBefore('.').replaceFirstChar { it.uppercase(Locale.ROOT) }
    }

    private fun directVideos(
        videoUrl: String,
        referer: String,
        label: String,
        quality: String? = null,
    ): List<Video> {
        val videoHeaders = headers.newBuilder().set("Referer", referer).build()

        if (videoUrl.contains(".m3u8", true)) {
            return playlistUtils.extractFromHls(
                playlistUrl = videoUrl,
                referer = referer,
                masterHeaders = videoHeaders,
                videoHeaders = videoHeaders,
                videoNameGen = { "$label - $it" },
            )
        }

        val videoTitle = listOfNotNull(label, quality ?: qualityOf(videoUrl)).joinToString(" - ")
        return listOf(Video(videoUrl = videoUrl, videoTitle = videoTitle, headers = videoHeaders))
    }

    private fun Element.getImageUrl(): String? {
        val image = if (tagName() == "img") this else selectFirst("img") ?: this
        return listOf("src", "data-src", "data-lazy-src")
            .firstNotNullOfOrNull { attr -> image.absUrl(attr).takeIf(String::isNotBlank) }
            ?: image.attr("abs:srcset").takeIf(String::isNotBlank)?.substringBefore(' ')
    }

    private fun parseDate(text: String): Long {
        val clean = DATE_REGEX.find(text)?.let { match ->
            "${match.groupValues[1]} ${match.groupValues[2]}, ${match.groupValues[3]}"
        } ?: text.substringBefore("—").trim()

        return runCatching { dateFormatter.parse(clean)?.time ?: 0L }.getOrDefault(0L)
    }

    private fun qualityOf(url: String): String? = QUALITY_REGEX.find(url)?.groupValues?.get(1)?.plus("p")

    private fun seriesPathFromEpisode(url: String): String {
        val path = url.substringBefore('?').trim().trimEnd('/')
        val episodePath = when {
            path.contains("/ver/") -> path.substringAfter("/ver/")
            path.startsWith("/") -> path.trimStart('/')
            else -> path
        }
        val slug = EPISODE_SUFFIX_REGEX.replace(episodePath, "")
            .let { SEASON_EPISODE_REGEX.replace(it, "") }
            .trim('-')
        return "/hentai/$slug"
    }

    private fun isDoodHost(host: String) = DOOD_HOSTS.any { it in host }

    private fun isStreamWishHost(host: String) = STREAM_WISH_HOSTS.any { it in host }

    private fun isVidHideHost(host: String) = VID_HIDE_HOSTS.any { it in host }

    private fun isFilemoonHost(host: String) = FILEMOON_HOSTS.any { it in host }

    private fun isVidMolyHost(host: String) = "vidmoly" in host || "moly" in host

    private fun isStreamTapeHost(host: String) = "streamtape" in host || "strtape" in host

    private fun isMp4UploadHost(host: String) = "mp4upload" in host

    private fun isYourUploadHost(host: String) = "yourupload" in host || "yourup" in host

    private fun isPixelDrainHost(host: String) = "pixeldrain" in host

    /*---------------------------- Extractors ----------------------------*/
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val vidMolyExtractor by lazy { VidMolyExtractor(client, headers) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }
    private val pixelDrainExtractor by lazy { PixelDrainExtractor() }

    private companion object {
        const val PREF_SERVER_KEY = "preferred_server"
        const val PREF_SERVER_AUTO = "Automático"
        const val PREF_QUALITY_KEY = "preferred_quality"
        const val PREF_QUALITY_DEFAULT = "1080p"

        val SERVER_LIST = listOf(
            PREF_SERVER_AUTO,
            "My3Cloud",
            "PlayMogo",
            "Videy",
            "Dood",
            "Voe",
            "MyVidPlay",
            "DoodStream",
            "StreamWish",
            "VidHide",
            "Filemoon",
            "VidMoly",
            "StreamTape",
            "MP4Upload",
            "YourUpload",
            "PixelDrain",
        )

        val QUALITY_LIST = listOf("360p", "480p", "720p", "1080p")

        val SERVER_ALIASES = mapOf(
            "My3Cloud" to listOf("my3cloud"),
            "PlayMogo" to listOf("playmogo"),
            "Videy" to listOf("videy"),
            "Dood" to listOf("dood"),
            "Voe" to listOf("voe"),
            "MyVidPlay" to listOf("myvidplay"),
            "DoodStream" to listOf("doodstream", "dood"),
            "StreamWish" to listOf("streamwish", "wish"),
            "VidHide" to listOf("vidhide"),
            "Filemoon" to listOf("filemoon"),
            "VidMoly" to listOf("vidmoly", "moly"),
            "StreamTape" to listOf("streamtape", "strtape"),
            "MP4Upload" to listOf("mp4upload"),
            "YourUpload" to listOf("yourupload"),
            "PixelDrain" to listOf("pixeldrain"),
        )

        val DOOD_HOSTS = listOf(
            "my3cloud",
            "myvidplay",
            "playmogo",
            "vide0",
            "doods",
            "dood",
            "ds2play",
            "ds2video",
            "do7go",
            "doply",
            "all3do",
            "mvidoo",
            "vidply",
            "poop",
            "dooood",
            "d000d",
            "d0000d",
        )

        val STREAM_WISH_HOSTS = listOf(
            "streamwish",
            "wishembed",
            "strwish",
            "swhoi",
            "kswplayer",
            "iplayerhls",
            "neko-stream",
            "multimovies",
            "uqloads",
        )

        val VID_HIDE_HOSTS = listOf(
            "vidhide",
            "ahvsh",
            "streamhide",
            "guccihide",
            "streamvid",
            "kinoger",
        )

        val FILEMOON_HOSTS = listOf(
            "filemoon",
            "fviplions",
        )

        val WHITESPACE_REGEX = Regex("\\s+")
        val QUALITY_REGEX = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)
        val TITLE_YEAR_REGEX = Regex("""\s*\(\d{4}\)\s*$""")
        val DATE_REGEX = Regex("""([A-Za-z]{3,})\.?\s+(\d{1,2}),\s+(\d{4})""")
        val EPISODE_NUMBER_REGEX = Regex("""(?:episodio|episode|ep)[-\s]*(\d+)""", RegexOption.IGNORE_CASE)
        val EPISODE_SUFFIX_REGEX = Regex("""-episodio-\d+(?:[.-]\d+)?$""", RegexOption.IGNORE_CASE)
        val SEASON_EPISODE_REGEX = Regex("""-\d+x\d+$""", RegexOption.IGNORE_CASE)
        val dateFormatter = SimpleDateFormat("MMM dd, yyyy", Locale.ENGLISH)

        private class GenreFilter : AnimeFilter.Select<String>("Género", GENRE_LABELS) {
            fun selected(): String? = GENRE_VALUES.getOrNull(state)?.takeIf(String::isNotBlank)
        }

        val GENRE_LABELS = arrayOf(
            "Todos",
            "Ahegao",
            "Anal",
            "Cosplay",
            "Escolar",
            "Live Action",
            "Milf",
            "NTR",
            "Original Collaboration",
            "Romance",
            "Sin Censura",
            "Sumisas",
            "Tetonas",
            "Virgenes",
        )

        val GENRE_VALUES = arrayOf(
            "",
            "ahegao",
            "anal",
            "cosplay",
            "escolar",
            "live-action",
            "milf",
            "ntr",
            "original-collaboration",
            "romance",
            "sin-censura",
            "sumisas",
            "tetonas",
            "virgenes",
        )
    }
}
