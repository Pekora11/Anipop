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
        val file = playerUrl.fragment?.substringBefore("&")?.takeIf(String::isNotBlank)
            ?: throw Exception("UPNShare: la URL no trae id ($url)")

        // La API se consulta desde dentro del reproductor, así que Referer/Origin son los suyos.
        val apiHeaders = headers.newBuilder()
            .set("Referer", "$origin/")
            .set("Origin", origin)
            .set("Accept", "application/json, text/plain, */*")
            .build()

        val resolveUrl = "$origin/api/public/resolve".toHttpUrl().newBuilder()
            .addQueryParameter("file1", file)
            .build()
        val resolveBody = runCatching { client.get(resolveUrl, apiHeaders).bodyString() }
            .getOrElse { throw Exception("UPNShare resolve: ${it.message.orEmpty().take(80)}") }
        val resolved = runCatching {
            json.parseToJsonElement(resolveBody).jsonObject["url"]?.jsonPrimitive?.contentOrNull
        }.getOrNull() ?: throw Exception("UPNShare resolve sin url: ${resolveBody.take(80)}")

        val embedUrl = resolved.toHttpUrlOrNull() ?: throw Exception("UPNShare url invalida: ${resolved.take(60)}")
        val slug = embedUrl.pathSegments.lastOrNull()?.takeIf(String::isNotBlank)
            ?: throw Exception("UPNShare sin slug: ${resolved.take(60)}")
        val streamUrl = "${embedUrl.scheme}://${embedUrl.host}/api/stream?s=$slug"
        val streamHeaders = headers.newBuilder()
            .set("Referer", resolved)
            .set("Origin", "${embedUrl.scheme}://${embedUrl.host}")
            .build()
        val streamBody = runCatching { client.get(streamUrl, streamHeaders).bodyString() }
            .getOrElse { throw Exception("UPNShare stream: ${it.message.orEmpty().take(80)}") }
        val data = runCatching {
            json.parseToJsonElement(streamBody).jsonObject["data"]?.jsonObject
        }.getOrNull() ?: throw Exception("UPNShare stream sin data: ${streamBody.take(80)}")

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

        if (candidates.isEmpty()) throw Exception("UPNShare sin fuentes. Claves: ${data.keys}")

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
