package eu.kanade.tachiyomi.animeextension.es.tvanime

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import keiyoushi.utils.bodyString
import keiyoushi.utils.get
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class HentaiYTExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
    private val json: Json,
) {

    suspend fun videosFromUrl(url: String, prefix: String): List<Video> {
        val playerUrl = url.toHttpUrl()
        val file = playerUrl.fragment?.substringBefore("&")?.takeIf(String::isNotBlank)
            ?: throw Exception("HentaiYT: la URL no trae id ($url)")

        // 1. Resolver embed real desde hentaiyt.pro
        val resolveHeaders = headers.newBuilder()
            .set("Accept", "application/json, text/plain, */*")
            .build()
        val apiUrl = "${baseUrl}/api/public/resolve?file1=$file"
        val resolveBody = runCatching { client.get(apiUrl, resolveHeaders).bodyString() }
            .getOrElse { throw Exception("HentaiYT resolve: ${it.message.orEmpty()}") }

        val data = json.parseToJsonElement(resolveBody) as? JsonObject
            ?: throw Exception("HentaiYT: API inválida: ${resolveBody.take(100)}")

        val embedUrl = data["url"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
            ?: throw Exception("HentaiYT: sin URL en respuesta")

        // 2. Extraer HLS/Byse desde datos del embed
        val variants = listOf(
            embedUrl, // directo (si existe)
            "${embedUrl}/index.m3u8", // m3u8 estándar si el embed lo tiene
        ).distinct()

        return emptyList()
    }
}
