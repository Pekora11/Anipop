import eu.kanade.tachiyomi.animesource.model.Video
import okhttp3.Headers

class HentaiYTExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {
    suspend fun videosFromUrl(url: String): List<Video> = emptyList()
}
