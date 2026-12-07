package eu.kanade.tachiyomi.animeextension.es.tvanime

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.utils.bodyString
import keiyoushi.utils.get
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/**
 * UPNShare (`uns.bio`) player.
 *
 * The embed URL carries the file id in its fragment. `/api/public/resolve?file1=<id>` returns
 * the current host (turboembed), whose `/api/stream?s=<slug>` endpoint holds the playback
 * metadata. Only deliverable sources are returned, so dead embeds simply resolve to nothing.
 */
class UpnShareExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
    private val json: Json,
    private val referer: String,
) {

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    suspend fun videosFromUrl(url: String, prefix: String = ""): List<Video> {
        val playerUrl = url.toHttpUrl()
        val origin = "${playerUrl.scheme}://${playerUrl.host}"
        val file = playerUrl.fragment?.substringBefore("&")?.takeIf(String::isNotBlank) ?: return emptyList()

        val resolveUrl = "$origin/api/public/resolve".toHttpUrl().newBuilder()
            .addQueryParameter("file1", file)
            .build()
        val resolved = runCatching {
            json.parseToJsonElement(client.get(resolveUrl, headers).bodyString())
                .jsonObject["url"]?.jsonPrimitive?.contentOrNull
        }.getOrNull() ?: return emptyList()

        val embedUrl = resolved.toHttpUrlOrNull() ?: return emptyList()
        val slug = embedUrl.pathSegments.lastOrNull()?.takeIf(String::isNotBlank) ?: return emptyList()
        val streamUrl = "${embedUrl.scheme}://${embedUrl.host}/api/stream?s=$slug"
        val streamHeaders = headers.newBuilder()
            .set("Referer", resolved)
            .set("Origin", "${embedUrl.scheme}://${embedUrl.host}")
            .build()
        val data = runCatching {
            json.parseToJsonElement(client.get(streamUrl, streamHeaders).bodyString())
                .jsonObject["data"]?.jsonObject
        }.getOrNull() ?: return emptyList()

        val candidates = buildList {
            listOf("file", "url", "src", "stream", "hls").forEach { key ->
                data[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)?.let(::add)
            }
            data["sources"]?.jsonArray?.forEach { element ->
                val source = element as? JsonObject ?: return@forEach
                (source["file"] ?: source["url"] ?: source["src"])
                    ?.jsonPrimitive?.contentOrNull
                    ?.takeIf(String::isNotBlank)
                    ?.let(::add)
            }
        }.distinct()

        return candidates.flatMap { candidate ->
            if (!candidate.contains(".m3u8", true)) {
                return@flatMap listOf(
                    Video(videoUrl = candidate, videoTitle = "${prefix}UPNShare", headers = streamHeaders),
                )
            }

            runCatching {
                playlistUtils.extractFromHls(
                    candidate,
                    referer = referer,
                    masterHeaders = streamHeaders,
                    videoHeaders = streamHeaders,
                    videoNameGen = { quality ->
                        if (quality.equals("Video", true)) "${prefix}UPNShare" else "$prefix UPNShare $quality"
                    },
                )
            }.getOrDefault(emptyList()).ifEmpty {
                listOf(Video(videoUrl = candidate, videoTitle = "${prefix}UPNShare", headers = streamHeaders))
            }
        }
    }
}
