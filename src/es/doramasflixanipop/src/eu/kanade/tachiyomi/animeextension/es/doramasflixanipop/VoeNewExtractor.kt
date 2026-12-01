package eu.kanade.tachiyomi.animeextension.es.doramasflixanipop

import android.util.Base64
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Headers
import okhttp3.OkHttpClient

private fun JsonElement?.textOrNull(): String? = (this as? JsonPrimitive)?.content

private fun JsonElement?.objectOrNull(): JsonObject? = this as? JsonObject

private fun JsonElement?.arrayOrNull(): JsonArray? = this as? JsonArray

/**
 * VOE cambió su reproductor: la página de voe.sx solo redirige por JavaScript y
 * el reproductor real guarda las fuentes cifradas en un script application/json.
 * El descifrado es el mismo que usa el propio reproductor (rot13, sustitución de
 * secuencias, base64, desplazamiento de caracteres y reversión).
 */
class VoeNewExtractor(
    private val client: OkHttpClient,
    private val json: Json,
) {
    private val mediaHeaders = Headers.headersOf(
        "User-Agent",
        USER_AGENT,
        "Accept",
        "*/*",
    )

    private val playlistUtils by lazy { PlaylistUtils(client, mediaHeaders) }

    fun videosFromUrl(url: String, prefix: String): List<Video> {
        var pageUrl = url
        var page = fetch(pageUrl) ?: return emptyList()

        // voe.sx redirige con window.location.href en lugar de HTTP
        REDIRECT_REGEX.find(page)?.let { redirect ->
            pageUrl = redirect.groupValues[1]
            page = fetch(pageUrl) ?: return emptyList()
        }

        val encoded = DATA_REGEX.find(page)?.groupValues?.get(1)?.trim()
            ?.removePrefix("[\"")?.removeSuffix("\"]")
            ?.takeIf(String::isNotBlank)
            ?: return emptyList()

        val data = decrypt(encoded) ?: return emptyList()
        val result = mutableListOf<Video>()
        val tracks = captionsFrom(data)

        data["source"]?.textOrNull()?.takeIf(String::isNotBlank)?.let { source ->
            runCatching {
                playlistUtils.extractFromHls(
                    source,
                    masterHeaders = mediaHeaders,
                    videoHeaders = mediaHeaders,
                    videoNameGen = { quality -> "$prefix VOE $quality" },
                    subtitleList = tracks,
                )
            }.getOrNull()?.let(result::addAll)
        }

        data["fallback"]?.arrayOrNull()?.forEach { element ->
            val obj = element.objectOrNull() ?: return@forEach
            val file = obj["file"]?.textOrNull()?.takeIf(String::isNotBlank) ?: return@forEach
            val label = obj["label"]?.textOrNull()?.takeIf(String::isNotBlank) ?: "MP4"
            result.add(
                Video(
                    file,
                    "$prefix VOE $label",
                    file,
                    mediaHeaders,
                    subtitleTracks = tracks,
                ),
            )
        }

        if (result.isEmpty()) {
            data["direct_access_url"]?.textOrNull()?.takeIf(String::isNotBlank)?.let { direct ->
                result.add(
                    Video(
                        direct,
                        "$prefix VOE MP4",
                        direct,
                        mediaHeaders,
                        subtitleTracks = tracks,
                    ),
                )
            }
        }

        return result.distinctBy { it.videoUrl }
    }

    private fun captionsFrom(data: JsonObject): List<Track> {
        val array = data["captions"]?.arrayOrNull() ?: return emptyList()
        return array.mapNotNull { element ->
            val obj = element.objectOrNull() ?: return@mapNotNull null
            val file = obj["file"]?.textOrNull() ?: return@mapNotNull null
            val label = obj["label"]?.textOrNull() ?: "Subtítulo"
            Track(file, label)
        }
    }

    private fun decrypt(encoded: String): JsonObject? {
        val rot13 = encoded.map { c ->
            when (c) {
                in 'A'..'Z' -> ((c - 'A' + 13) % 26 + 'A'.code).toChar()
                in 'a'..'z' -> ((c - 'a' + 13) % 26 + 'a'.code).toChar()
                else -> c
            }
        }.joinToString("")

        val withoutPatterns = PATTERN_REGEX.replace(rot13, "")
        val first = String(Base64.decode(withoutPatterns, Base64.DEFAULT), Charsets.ISO_8859_1)
        val shifted = first.map { (it.code - 3).toChar() }.joinToString("")
        val reversed = shifted.reversed()
        val plain = String(Base64.decode(reversed, Base64.DEFAULT), Charsets.UTF_8).trim()
        // El reproductor añadió una capa extra: el resultado del descifrado ya
        // no es el JSON, sino su representación en Base64. Aceptamos las dos.
        val payload = if (plain.startsWith("{")) {
            plain
        } else {
            runCatching {
                String(Base64.decode(plain, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrDefault(plain)
        }
        return runCatching { json.decodeFromString<JsonObject>(payload) }.getOrNull()
    }

    private fun fetch(url: String): String? = runCatching {
        client.newCall(GET(url, headers = mediaHeaders)).execute().use { response ->
            val body = response.body.string()
            if (!response.isSuccessful) throw Exception("VOE HTTP ${response.code}")
            if (body.isBlank()) throw Exception("VOE vacío")
            body
        }
    }.getOrNull()

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        private val REDIRECT_REGEX = Regex("""window\.location\.href\s*=\s*'([^']+)';""")
        private val DATA_REGEX = Regex("""<script type="application/json">([\s\S]*?)</script>""")
        private val PATTERN_REGEX = Regex(
            listOf("@$", "^^", "~@", "%?", "*~", "!!", "#&").joinToString("|") {
                Regex.escape(it)
            },
        )
    }
}
