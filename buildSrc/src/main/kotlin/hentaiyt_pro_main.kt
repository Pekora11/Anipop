package hentaiyt_pro

import eu.kanade.tachiyomi.animeextension.es.hentaiyt.HentaiYTExtractor
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.OkHttpClient

fun main() {
    val client = OkHttpClient()
    val headers = Headers.Builder().build()
    val extractor = HentaiYTExtractor(client, headers, Json { ignoreUnknownKeys = true })

    println("Extensiones de hentaiyt.pro:")
    
    // URL de ejemplo (usando un endpoint real si existe)
    val testUrl = "https://hentaiyt.pro/episodio/test/"
    val videos = extractor.videosFromUrl(testUrl, "HentaiYT · ")
    
    println("OK videos=${videos.size}")
    videos.forEach { v ->
        println("${v.videoTitle} - ${v.videoUrl.take(80)}")
        println("HEADERS: ${v.headers}")
    }
}
