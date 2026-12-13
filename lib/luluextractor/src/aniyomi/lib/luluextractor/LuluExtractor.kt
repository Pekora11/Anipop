package aniyomi.lib.luluextractor

import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import keiyoushi.lib.autoUnpacker
import keiyoushi.utils.bodyString
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.util.regex.Pattern

class LuluExtractor(private val client: OkHttpClient, private val baseHeaders: Headers) {

    // Referer/Origin se calculan por cada URL: Lulu usa muchos dominios espejo
    // (luluvdo, lulustream, lulu.st...) y el m3u8 solo responde si coinciden con el embed.
    // Se usa set() para reemplazar el Referer del sitio anfitrión; con add() se enviaban dos.
    private fun requestHeaders(url: String): Headers {
        val origin = url.toHttpUrl().let { "${it.scheme}://${it.host}" }
        return baseHeaders.newBuilder()
            .set("Referer", "$origin/")
            .set("Origin", origin)
            .build()
    }

    // Credit: https://github.com/skoruppa/docchi-stremio-addon/blob/main/app/players/lulustream.py
    fun videosFromUrl(url: String, prefix: String): List<Video> {
        val videos = mutableListOf<Video>()

        try {
            val headers = requestHeaders(url)
            val html = client.newCall(GET(url, headers)).execute().bodyString()
            val m3u8Url = extractM3u8Url(html) ?: return emptyList()
            val fixedUrl = fixM3u8Link(m3u8Url)
            val quality = getResolution(fixedUrl, headers)

            videos.add(Video(videoUrl = fixedUrl, videoTitle = "${prefix}Lulu - $quality", headers = headers))
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return videos
    }

    private fun extractM3u8Url(html: String): String? {
        // Primero el script desempacado (si el reproductor viene ofuscado) y luego el HTML tal cual.
        val candidates = buildList {
            if (html.contains("eval(function(p,a,c,k,e")) autoUnpacker(html)?.let(::add)
            add(html)
        }
        for (text in candidates) {
            val normalized = text.replace("\\/", "/")
            for (regex in SOURCE_REGEXES) {
                regex.find(normalized)?.groupValues?.get(1)?.let { return it }
            }
        }
        return null
    }

    private fun fixM3u8Link(link: String): String {
        val paramOrder = listOf("t", "s", "e", "f")
        val params = Pattern.compile("[?&]([^=]*)=([^&]*)").matcher(link).let { matcher ->
            generateSequence { if (matcher.find()) matcher.group(1) to matcher.group(2) else null }.toList()
        }

        val paramDict = mutableMapOf<String, String>()
        val extraParams = mutableMapOf<String, String>()

        params.forEachIndexed { index, (key, value) ->
            if (key.isNullOrEmpty()) {
                if (index < paramOrder.size) {
                    if (value != null) {
                        paramDict[paramOrder[index]] = value
                    }
                }
            } else {
                if (value != null) {
                    extraParams[key] = value
                }
            }
        }

        extraParams["i"] = "0.3"
        extraParams["sp"] = "0"

        val baseUrl = link.split("?")[0]

        val fixedLink = baseUrl.toHttpUrl().newBuilder()
        paramOrder.filter { paramDict.containsKey(it) }.forEach { key ->
            fixedLink.addQueryParameter(key, paramDict[key])
        }
        extraParams.forEach { (key, value) ->
            fixedLink.addQueryParameter(key, value)
        }

        return fixedLink.build().toString()
    }

    private fun getResolution(m3u8Url: String, headers: Headers): String = try {
        val content = client.newCall(GET(m3u8Url, headers)).execute()
            .bodyString()

        Pattern.compile("RESOLUTION=\\d+x(\\d+)")
            .matcher(content)
            .takeIf { it.find() }
            ?.group(1)
            ?.let { "${it}p" }
            ?: "Unknown"
    } catch (_: Exception) {
        "Unknown"
    }

    private companion object {
        // Tolera espacios, comillas simples/dobles y el formato jwplayer o "file" suelto.
        val SOURCE_REGEXES = listOf(
            Regex("""sources\s*:\s*\[\s*\{\s*file\s*:\s*["'](https?://[^"']+)["']"""),
            Regex("""["'](https?://[^"'\s]+\.m3u8[^"'\s]*)["']"""),
        )
    }
}
