package hentaiyt_pro

import eu.kanade.tachiyomi.animeextension.es.hentaiyt.HentaiYTExtractor
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.OkHttpClient

fun main() {
    val client = OkHttpClient()
    val headers = Headers.Builder().build()
    val extractor = HentaiYTExtractor(client, headers, Json { ignoreUnknownKeys = true })

    // URL de prueba (similar a TVAnime)
    val url = "https://hentaiyt.pro/episodio/nuki-nuki-zupposism-capitulo-1/"
    val videos = extractor.videosFromUrl(url, "HentaiYT · ")
    
    println("OK videos=${videos.size}")
    videos.forEach { v ->
        println("${v.videoTitle} - ${v.videoUrl.take(80)}")
        println("HEADERS: ${v.headers}")
        println()
    }
}
