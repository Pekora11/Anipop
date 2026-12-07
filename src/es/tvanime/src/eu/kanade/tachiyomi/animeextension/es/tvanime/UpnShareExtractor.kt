package eu.kanade.tachiyomi.animeextension.es.tvanime

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import keiyoushi.utils.bodyString
import keiyoushi.utils.get
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * UPNShare (`uns.bio`) player.
 *
 * Flujo (verificado con una captura de Chrome real):
 * 1. `GET <uns>/api/public/resolve?file1=<id>` devuelve la URL del embed (turboembed.com/<slug>).
 * 2. `/api/stream?s=<slug>` solo trae metadatos y anuncios, NO la fuente.
 * 3. `GET <turboembed>/api/stream/tracking?c=<AES-128-CBC(slug)>` responde 204 y entrega la URL
 *    del video cifrada (AES-128-CBC, hex) en la cabecera `x-tracking`.
 * 4. El HLS (master .txt, segmentos .woff2 que en realidad son MP4) se pide con
 *    `Referer: https://turboembed.com/<slug>`; sin ese Referer el CDN responde 403.
 */
class UpnShareExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
    private val json: Json,
) {

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    suspend fun videosFromUrl(url: String, prefix: String = ""): List<Video> {
        val playerUrl = url.toHttpUrl()
        val origin = "${playerUrl.scheme}://${playerUrl.host}"
        val file = playerUrl.fragment?.substringBefore("&")?.takeIf(String::isNotBlank)
            ?: throw Exception("UPNShare: la URL no trae id ($url)")

        // 1) Resolver el embed real.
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
        val host = embedUrl.host
        val embedOrigin = "${embedUrl.scheme}://$host"

        // 2) Pedir la URL del stream (viene cifrada en la cabecera x-tracking).
        val trackingHeaders = headers.newBuilder()
            .set("Referer", "$embedOrigin/$slug")
            .set("Accept", "application/json, text/plain, */*")
            .build()
        val trackingUrl = "$embedOrigin/api/stream/tracking?c=${encrypt(slug, host)}"
        val (encrypted, status) = client.newCall(GET(trackingUrl, trackingHeaders)).execute().use {
            it.header("x-tracking").orEmpty() to it.code
        }
        if (encrypted.isBlank()) throw Exception("UPNShare: sin x-tracking (HTTP $status)")

        val stream = runCatching {
            json.parseToJsonElement(decrypt(encrypted, host)).jsonObject["stream"]?.jsonObject
        }.getOrNull() ?: throw Exception("UPNShare: x-tracking no se pudo descifrar")

        // 3) Reproducir el HLS directo del CDN; la ruta "tiktok" (URLs firmadas) queda de respaldo.
        val (hlsUrl, referer) = listOfNotNull(
            stream["hls"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)?.let { it to "$embedOrigin/$slug" },
            stream["tiktok"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)?.let { it to "$embedOrigin/" },
        ).firstOrNull() ?: return emptyList()

        val mediaHeaders = headers.newBuilder()
            .set("Referer", referer)
            .set("Accept", "*/*")
            .build()

        val videos = runCatching {
            playlistUtils.extractFromHls(
                hlsUrl,
                referer = "",
                masterHeaders = mediaHeaders,
                videoHeaders = mediaHeaders,
                videoNameGen = { quality ->
                    if (quality.equals("Video", true)) "${prefix}UPNShare" else "$prefix UPNShare $quality"
                },
            )
        }.getOrDefault(emptyList()).ifEmpty {
            listOf(Video(videoUrl = hlsUrl, videoTitle = "${prefix}UPNShare", headers = mediaHeaders))
        }

        // Playlists ".txt" y segmentos ".woff2"/".image": FFmpeg los bloquea por su extensión.
        return videos.map { video ->
            video.copy(
                mpvArgs = video.mpvArgs.filterNot { it.first == "demuxer-lavf-o" } +
                    ("demuxer-lavf-o" to "extension_picky=0,allowed_segment_extensions=ALL,allowed_extensions=ALL"),
            )
        }
    }

    // ---- simpleCrypto del reproductor: AES-128-CBC con clave/IV derivados de caracteres fijos ----

    private fun keyHex(): String {
        // El JS añade el día UTC al final, pero la clave se corta a 32 caracteres antes de llegar ahí.
        return KEY_CODE_POINTS.joinToString("") { Integer.toHexString(it) }.take(32).padEnd(32, '0')
    }

    private fun ivHex(host: String): String {
        val salt = SALT_CODE_POINTS.joinToString("") { Integer.toHexString(it) }
        val hostHex = host.toByteArray().joinToString("") { "%02x".format(it) }
        return (salt + hostHex).take(32).padEnd(32, '0')
    }

    private fun cipher(mode: Int, host: String): Cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
        init(mode, SecretKeySpec(hexToBytes(keyHex()), "AES"), IvParameterSpec(hexToBytes(ivHex(host))))
    }

    private fun encrypt(plain: String, host: String): String = cipher(Cipher.ENCRYPT_MODE, host)
        .doFinal(plain.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun decrypt(hex: String, host: String): String = String(cipher(Cipher.DECRYPT_MODE, host).doFinal(hexToBytes(hex)), Charsets.UTF_8)

    private fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) {
        hex.substring(it * 2, it * 2 + 2).toInt(16).toByte()
    }

    companion object {
        private val KEY_CODE_POINTS = intArrayOf(
            0x1D54A, 0x1D53C, 0x1D56E, 0x1D681, 0x1D53C, 0x1D683,
            0x1D4DA, 0x1D4D4, 0x1D4E8, 0x1D7D9, 0x1D7DA, 0x1D7DB,
        )
        private val SALT_CODE_POINTS = intArrayOf(0x1F510, 0x1F5DD, 0x1F511, 0x1F6AA, 0x1F6E1, 0x26A1)
    }
}
