package eu.kanade.tachiyomi.animeextension.es.latinohentai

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
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.utils.parallelCatchingFlatMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uy.kohesive.injekt.injectLazy
import java.util.Locale

@Source
abstract class LatinoHentai : DooPlay() {

    private val json: Json by injectLazy()

    // ============================== Spanish UI =============================

    override val latestUpdatesPath = "episodio"

    override val episodeSeasonPrefix = "Temporada"
    override val episodeMovieText = "Película"

    override val prefQualityTitle = "Calidad preferida"

    override val selectFilterText = "<Seleccionar>"
    override val genreFilterHeader = "NOTA: ¡Los filtros se ignoran si usas la búsqueda por nombre!"
    override val genresMissingWarning = "Pulsa 'Restablecer' para intentar mostrar los géneros"
    override val genresListMessage = "Género"

    override val additionalInfoItems = listOf("Título original", "Temporadas", "Episodios")

    // El menú del tema no usa la etiqueta inglesa "Genre"; los géneros están enlazados
    // directamente a /genero/<slug>/.
    override fun genresListSelector() = "li.cat-item > a[href*='/genero/']"

    // =============================== Videos ===============================

    override suspend fun getVideoList(episode: SEpisode): List<Video> {
        val pageUrl = baseUrl + episode.url
        val document = client.newCall(GET(pageUrl, headers))
            .awaitSuccess()
            .use { it.asJsoup() }

        val options = document.select("li.dooplay_player_option[data-post][data-nume][data-type]")
            .mapNotNull { element ->
                PlayerOption(
                    post = element.attr("data-post"),
                    nume = element.attr("data-nume"),
                    type = element.attr("data-type"),
                ).takeIf { it.post.isNotBlank() && it.nume.isNotBlank() && it.type.isNotBlank() }
            }
            .distinct()

        if (options.isEmpty()) return emptyList()

        return options
            .parallelCatchingFlatMap { option ->
                val embed = fetchEmbed(option, pageUrl) ?: return@parallelCatchingFlatMap emptyList()
                resolveEmbed(embed, pageUrl)
            }
            .distinctBy { it.videoUrl }
            .sortVideos()
    }

    private suspend fun fetchEmbed(option: PlayerOption, pageUrl: String): Embed? = runCatching {
        val body = FormBody.Builder()
            .add("action", "doo_player_ajax")
            .add("post", option.post)
            .add("nume", option.nume)
            .add("type", option.type)
            .build()

        val responseBody = client.newCall(POST("$baseUrl/wp-admin/admin-ajax.php", ajaxHeaders(pageUrl), body))
            .awaitSuccess()
            .use { it.body.string() }

        val payload = json.parseToJsonElement(responseBody).jsonObject
        val embedUrl = payload["embed_url"]?.jsonPrimitive?.contentOrNull
        val embedType = payload["type"]?.jsonPrimitive?.contentOrNull

        if (embedUrl.isNullOrBlank() || embedType.isNullOrBlank() || embedType == "false") {
            null
        } else {
            Embed(url = embedUrl, type = embedType)
        }
    }.getOrNull()

    private suspend fun resolveEmbed(embed: Embed, pageUrl: String): List<Video> {
        directWrapperVideos(embed.url, pageUrl)?.let { return it }

        return when (embed.type.lowercase(Locale.ROOT)) {
            "mp4" -> resolveMp4(embed.url, pageUrl)
            else -> resolveIframe(embed.url, pageUrl)
        }
    }

    private fun resolveMp4(embedUrl: String, pageUrl: String): List<Video> {
        val source = embedUrl.toHttpUrlOrNull()?.queryParameter("source")
        if (!source.isNullOrBlank() && source.startsWith("http")) {
            val quality = playerQuality(embedUrl) ?: qualityOf(source)
            return directVideos(source, pageUrl, "LatinoHentai MP4", quality)
        }

        if (embedUrl.contains(".mp4", true) || embedUrl.contains(".m3u8", true)) {
            return directVideos(embedUrl, pageUrl, "LatinoHentai MP4")
        }

        val document = runCatching {
            client.newCall(GET(embedUrl, headers)).execute().use { it.asJsoup() }
        }.getOrNull() ?: return emptyList()

        val sourceElement = document.selectFirst("video source[src], source[src], video[src]")
            ?: return emptyList()
        val videoUrl = sourceElement.attr("abs:src").ifBlank { sourceElement.attr("src") }
        if (videoUrl.isBlank()) return emptyList()

        val quality = normalizeQuality(sourceElement.attr("size")) ?: qualityOf(videoUrl)
        return directVideos(videoUrl, pageUrl, "LatinoHentai MP4", quality)
    }

    private fun directWrapperVideos(embedUrl: String, pageUrl: String): List<Video>? {
        val videoUrl = embedUrl.toHttpUrlOrNull()?.queryParameter("video") ?: return null
        if (!videoUrl.startsWith("http")) return null
        return directVideos(videoUrl, pageUrl, "LatinoHentai")
    }

    private suspend fun resolveIframe(embedUrl: String, pageUrl: String): List<Video> {
        val host = embedUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()

        val videos = when {
            isDoodHost(host) -> doodVideos(embedUrl, pageUrl)
            host.contains("voe") -> voeExtractor.videosFromUrl(embedUrl, "LatinoHentai Voe")
            isStreamWishHost(host) -> streamWishExtractor.videosFromUrl(embedUrl) {
                "LatinoHentai StreamWish - $it"
            }
            isVidHideHost(host) -> vidHideExtractor.videosFromUrl(embedUrl) {
                "LatinoHentai VidHide - $it"
            }
            isFilemoonHost(host) -> filemoonExtractor.videosFromUrl(
                embedUrl,
                prefix = "LatinoHentai Filemoon",
                headers = headers,
                referer = pageUrl,
            )
            isVidMolyHost(host) -> vidMolyExtractor.videosFromUrl(embedUrl, "LatinoHentai VidMoly")
            isStreamTapeHost(host) -> streamTapeExtractor.videosFromUrl(embedUrl, "LatinoHentai StreamTape")
            isMp4UploadHost(host) -> mp4uploadExtractor.videosFromUrl(embedUrl, headers, prefix = "LatinoHentai")
            isYourUploadHost(host) -> yourUploadExtractor.videoFromUrl(embedUrl, headers, prefix = "LatinoHentai")
            isPixelDrainHost(host) -> pixelDrainExtractor.videosFromUrl(embedUrl, prefix = "LatinoHentai")
            else -> emptyList()
        }

        if (videos.isNotEmpty()) return videos

        return universalExtractor.videosFromUrl(
            origRequestUrl = embedUrl,
            origRequestHeader = streamHeaders(pageUrl),
            prefix = "LatinoHentai",
        )
    }

    private fun doodVideos(embedUrl: String, pageUrl: String): List<Video> = doodExtractor.videosFromUrl(embedUrl)
        .map { it.copy(headers = streamHeaders(pageUrl)) }

    private fun directVideos(
        videoUrl: String,
        referer: String,
        label: String,
        quality: String? = null,
    ): List<Video> {
        val videoHeaders = streamHeaders(referer)

        if (videoUrl.contains(".m3u8", true)) {
            return playlistUtils.extractFromHls(
                playlistUrl = videoUrl,
                referer = referer,
                masterHeaders = videoHeaders,
                videoHeaders = videoHeaders,
                videoNameGen = { "$label - $it" },
            )
        }

        val videoTitle = listOfNotNull(label, quality ?: qualityOf(videoUrl))
            .joinToString(" - ")

        return listOf(
            Video(
                videoUrl = videoUrl,
                videoTitle = videoTitle,
                headers = videoHeaders,
            ),
        )
    }

    private fun playerQuality(embedUrl: String): String? = runCatching {
        val document = client.newCall(GET(embedUrl, headers)).execute().use { it.asJsoup() }
        val sourceElement = document.selectFirst("video source[src], source[src], video[src]")
        normalizeQuality(sourceElement?.attr("size"))
    }.getOrNull()

    private fun normalizeQuality(value: String?): String? {
        val quality = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (quality.endsWith("p", true)) quality.lowercase(Locale.ROOT) else "${quality}p"
    }

    private fun qualityOf(url: String): String? = qualityRegex.find(url)?.groupValues?.get(1)?.plus("p")

    private fun ajaxHeaders(pageUrl: String): Headers = headers.newBuilder()
        .set("Accept", "application/json, text/javascript, */*; q=0.01")
        .set("X-Requested-With", "XMLHttpRequest")
        .set("Origin", baseUrl)
        .set("Referer", pageUrl)
        .build()

    private fun streamHeaders(referer: String): Headers = headers.newBuilder()
        .set("Referer", referer)
        .build()

    private fun isDoodHost(host: String) = DOOD_HOSTS.any { it in host }

    private fun isStreamWishHost(host: String) = STREAM_WISH_HOSTS.any { it in host }

    private fun isVidHideHost(host: String) = VID_HIDE_HOSTS.any { it in host }

    private fun isFilemoonHost(host: String) = FILEMOON_HOSTS.any { it in host }

    private fun isVidMolyHost(host: String) = "vidmoly" in host || "moly" in host

    private fun isStreamTapeHost(host: String) = "streamtape" in host || "strtape" in host

    private fun isMp4UploadHost(host: String) = "mp4upload" in host

    private fun isYourUploadHost(host: String) = "yourupload" in host || "yourup" in host

    private fun isPixelDrainHost(host: String) = "pixeldrain" in host

    private data class PlayerOption(
        val post: String,
        val nume: String,
        val type: String,
    )

    private data class Embed(
        val url: String,
        val type: String,
    )

    /*---------------------------- Extractors ----------------------------*/
    private val playlistUtils by lazy { PlaylistUtils(client) }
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

    companion object {
        private val qualityRegex = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)

        private val DOOD_HOSTS = listOf(
            "my3cloud",
            "myvidplay",
            "doodstream",
            "dood.",
            "ds2play",
            "ds2video",
            "dooood",
            "d000d",
            "d0000d",
        )

        private val STREAM_WISH_HOSTS = listOf(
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

        private val VID_HIDE_HOSTS = listOf(
            "vidhide",
            "ahvsh",
            "streamhide",
            "guccihide",
            "streamvid",
            "kinoger",
        )

        private val FILEMOON_HOSTS = listOf(
            "filemoon",
            "fviplions",
        )
    }
}
