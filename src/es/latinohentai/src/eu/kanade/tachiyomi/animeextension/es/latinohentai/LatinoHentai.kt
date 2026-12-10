package eu.kanade.tachiyomi.animeextension.es.latinohentai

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
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.dooplay.DooPlay
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.utils.addListPreference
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

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_AUTO,
            title = "Servidor preferido",
            summary = "%s",
            entries = SERVER_LIST,
            entryValues = SERVER_LIST,
        )

        super.setupPreferenceScreen(screen)
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(videoSortPrefKey, videoSortPrefDefault).orEmpty()
        val preferred = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_AUTO).orEmpty()

        // Coincidencia por palabra completa: así "Play" no confunde con "MyVidPlay".
        val preferredRegex = if (preferred == PREF_SERVER_AUTO) {
            null
        } else {
            Regex("(?<![\\p{L}\\d])${Regex.escape(preferred)}(?![\\p{L}\\d])", RegexOption.IGNORE_CASE)
        }

        // Primero la calidad elegida y, dentro de la misma calidad, el servidor
        // preferido. Si el servidor es "Automático" se conserva el orden base.
        return sortedWith(
            compareBy(
                { if (it.videoTitle.contains(quality, true)) 1 else 0 },
                { if (preferredRegex?.containsMatchIn(it.videoTitle) == true) 1 else 0 },
            ),
        ).reversed()
    }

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
                    title = element.selectFirst("span.title")?.text()
                        ?.replace(whitespaceRegex, " ")
                        ?.trim()
                        .orEmpty(),
                ).takeIf { it.post.isNotBlank() && it.nume.isNotBlank() && it.type.isNotBlank() }
            }
            .distinct()

        if (options.isEmpty()) return emptyList()

        return options
            .parallelCatchingFlatMap { option ->
                val embed = fetchEmbed(option, pageUrl) ?: return@parallelCatchingFlatMap emptyList()
                resolveEmbed(embed, pageUrl, option.title)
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

    private suspend fun resolveEmbed(embed: Embed, pageUrl: String, serverTitle: String): List<Video> {
        directWrapperVideos(embed.url, pageUrl, serverTitle)?.let { return it }

        return when (embed.type.lowercase(Locale.ROOT)) {
            "mp4" -> resolveMp4(embed.url, pageUrl, serverTitle)
            else -> resolveIframe(embed.url, pageUrl, serverTitle)
        }
    }

    private fun resolveMp4(embedUrl: String, pageUrl: String, serverTitle: String): List<Video> {
        val label = combinedLabel(serverTitle, "LatinoHentai MP4")

        val source = embedUrl.toHttpUrlOrNull()?.queryParameter("source")
        if (!source.isNullOrBlank() && source.startsWith("http")) {
            val quality = playerQuality(embedUrl) ?: qualityOf(source)
            return directVideos(source, pageUrl, label, quality)
        }

        if (embedUrl.contains(".mp4", true) || embedUrl.contains(".m3u8", true)) {
            return directVideos(embedUrl, pageUrl, label)
        }

        val document = runCatching {
            client.newCall(GET(embedUrl, headers)).execute().use { it.asJsoup() }
        }.getOrNull() ?: return emptyList()

        val sourceElement = document.selectFirst("video source[src], source[src], video[src]")
            ?: return emptyList()
        val videoUrl = sourceElement.attr("abs:src").ifBlank { sourceElement.attr("src") }
        if (videoUrl.isBlank()) return emptyList()

        val quality = normalizeQuality(sourceElement.attr("size")) ?: qualityOf(videoUrl)
        return directVideos(videoUrl, pageUrl, label, quality)
    }

    private fun directWrapperVideos(embedUrl: String, pageUrl: String, serverTitle: String): List<Video>? {
        val videoUrl = embedUrl.toHttpUrlOrNull()?.queryParameter("video") ?: return null
        if (!videoUrl.startsWith("http")) return null

        val wrapperHost = embedUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
        val hostLabel = when {
            "hentai-ia" in wrapperHost -> "Hentai-IA"
            "pxd" in wrapperHost -> "PxD"
            else -> serverForHost(wrapperHost)
        }
        return directVideos(videoUrl, pageUrl, combinedLabel(serverTitle, hostLabel))
    }

    private suspend fun resolveIframe(embedUrl: String, pageUrl: String, serverTitle: String): List<Video> {
        val host = embedUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
        val label = combinedLabel(serverTitle, serverForHost(host))

        val videos = when {
            isDoodHost(host) -> labelVideos(doodVideos(embedUrl, pageUrl), label)
            host.contains("voe") -> labelVideos(voeExtractor.videosFromUrl(embedUrl, "Voe"), label)
            isStreamWishHost(host) -> labelVideos(
                streamWishExtractor.videosFromUrl(embedUrl, "StreamWish"),
                label,
            )
            isVidHideHost(host) -> labelVideos(
                vidHideExtractor.videosFromUrl(embedUrl) { "VidHide - $it" },
                label,
            )
            isFilemoonHost(host) -> labelVideos(
                filemoonExtractor.videosFromUrl(
                    embedUrl,
                    prefix = "Filemoon",
                    headers = headers,
                    referer = pageUrl,
                ),
                label,
            )
            isVidMolyHost(host) -> labelVideos(vidMolyExtractor.videosFromUrl(embedUrl, "VidMoly"), label)
            isStreamTapeHost(host) -> labelVideos(streamTapeExtractor.videosFromUrl(embedUrl, "StreamTape"), label)
            isMp4UploadHost(host) -> labelVideos(
                mp4uploadExtractor.videosFromUrl(embedUrl, headers, prefix = "MP4Upload"),
                label,
            )
            isYourUploadHost(host) -> labelVideos(
                yourUploadExtractor.videoFromUrl(embedUrl, headers, prefix = "YourUpload"),
                label,
            )
            isPixelDrainHost(host) -> labelVideos(
                pixelDrainExtractor.videosFromUrl(embedUrl, prefix = "PixelDrain"),
                label,
            )
            else -> emptyList()
        }

        if (videos.isNotEmpty()) return videos

        return labelVideos(
            universalExtractor.videosFromUrl(
                origRequestUrl = embedUrl,
                origRequestHeader = streamHeaders(pageUrl),
                prefix = label,
            ),
            label,
        )
    }

    private fun doodVideos(embedUrl: String, pageUrl: String): List<Video> = doodExtractor.videosFromUrl(embedUrl)
        .map { it.copy(headers = streamHeaders(pageUrl)) }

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

    private fun combinedLabel(serverTitle: String, hostLabel: String): String {
        val title = serverTitle.trim()
        return when {
            title.isBlank() -> hostLabel
            hostLabel.isBlank() || title.equals(hostLabel, true) ||
                title.contains(hostLabel, true) -> title
            else -> "$title ($hostLabel)"
        }
    }

    private fun serverForHost(host: String): String = when {
        "my3cloud" in host -> "My3Cloud"
        "myvidplay" in host -> "MyVidPlay"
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
        val title: String,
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
        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_AUTO = "Automático"

        private val SERVER_LIST = listOf(
            PREF_SERVER_AUTO,
            // Nombres que muestra el propio reproductor del sitio
            "JW",
            "Play",
            "Vip",
            "Dood",
            "Voe",
            "Netu",
            "SH",
            // Hosts reales de los servidores
            "PxD",
            "Hentai-IA",
            "LatinoHentai MP4",
            "My3Cloud",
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

        private val whitespaceRegex = Regex("\\s+")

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
