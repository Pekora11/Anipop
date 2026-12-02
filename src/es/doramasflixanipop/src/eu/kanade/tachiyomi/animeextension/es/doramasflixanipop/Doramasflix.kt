package eu.kanade.tachiyomi.animeextension.es.doramasflixanipop

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.burstcloudextractor.BurstCloudExtractor
import aniyomi.lib.dailymotionextractor.DailymotionExtractor
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.fastreamextractor.FastreamExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.mixdropextractor.MixDropExtractor
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamlareextractor.StreamlareExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.upstreamextractor.UpstreamExtractor
import aniyomi.lib.uqloadextractor.UqloadExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.vudeoextractor.VudeoExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import keiyoushi.annotation.Source
import keiyoushi.utils.AnimeHttpLegacySource
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import uy.kohesive.injekt.injectLazy

@Source
abstract class Doramasflix :
    AnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val json: Json by injectLazy()

    private val preferences by getPreferencesLazy()

    // El usuario puede elegir qué servidor se coloca primero en la lista de
    // vídeos. No se elimina ninguno: solo cambia el orden.
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_PREFERRED_SERVER,
            default = PREF_SERVER_AUTO,
            title = "Servidor preferido",
            summary = "%s",
            entries = PREFERRED_SERVER_NAMES,
            entryValues = PREFERRED_SERVER_VALUES,
        )
    }

    private val apiHeaders: Headers by lazy {
        headers.newBuilder().apply {
            add("Content-Type", "application/json")
            add("Origin", baseUrl)
            add("Referer", "$baseUrl/")
            add("x-brand-host", HOST)
            add("x-forwarded-host", HOST)
        }.build()
    }

    private val embedHeaders: Headers by lazy {
        headers.newBuilder().apply {
            add("Origin", baseUrl)
            add("Referer", "$baseUrl/")
        }.build()
    }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchPage(page, "", getFilterList(), SORT_POPULAR)

    override fun popularAnimeRequest(page: Int): Request = throw UnsupportedOperationException()

    override fun popularAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException()

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchPage(page, "", getFilterList(), SORT_LATEST)

    override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException()

    override fun latestUpdatesParse(response: Response): AnimesPage = throw UnsupportedOperationException()

    // =============================== Search ===============================

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage = fetchPage(page, query, filters, SORT_POPULAR)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request = throw UnsupportedOperationException()

    override fun searchAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException()

    // =============================== Filters ==============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Tipo de contenido"),
        TypeFilter(),
    )

    private class TypeFilter :
        AnimeFilter.Select<String>(
            "Tipo",
            arrayOf("Doramas", "Películas", "Variedades"),
        )

    // Aniyomi usa estos métodos para "Abrir en WebView". La URL interna de la
    // extensión es una referencia (tipo|slug|id), no una URL navegable.
    override fun getAnimeUrl(anime: SAnime): String {
        val ref = anime.url.toRef()
        return when (ref.type) {
            TYPE_MOVIE -> "$baseUrl/peliculas/${ref.slug}"
            TYPE_VARIETY -> "$baseUrl/variedades/${ref.slug}"
            else -> "$baseUrl/doramas/${ref.slug}"
        }
    }

    override fun getEpisodeUrl(episode: SEpisode): String {
        val ref = episode.url.toRef()
        if (ref.type == TYPE_MOVIE) return "$baseUrl/peliculas/${ref.slug}"
        if (ref.extra.isNotBlank()) return "$baseUrl/capitulos/${ref.extra}"

        val match = Regex("""T(\d+)E(\d+(?:\.\d+)?)""").find(episode.name)
            ?: EPISODE_NUMBER_REGEX.find(episode.name)
        val season = match?.groupValues?.getOrNull(1)?.trimStart('T', 't').orEmpty()
        val number = match?.groupValues?.getOrNull(2).orEmpty()
        return if (ref.slug.isNotBlank() && season.isNotBlank() && number.isNotBlank()) {
            "$baseUrl/capitulos/${ref.slug}-${season}x$number"
        } else {
            "$baseUrl/doramas/${ref.slug}"
        }
    }

    // =========================== Anime details ============================

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val ref = anime.url.toRef()
        val data = executeQuery(
            if (ref.type == TYPE_MOVIE) MOVIE_DETAIL_QUERY else DORAMA_DETAIL_QUERY,
            mapOf("slug" to ref.slug),
        )
        val detail = data[
            if (ref.type == TYPE_MOVIE) "detailMovie" else "detailDorama",
        ]?.asJsonObjectOrNull() ?: return anime

        detail["name_es"]?.asTextOrNull()?.takeIf(String::isNotBlank)?.let { anime.title = it }
        detail["name"]?.asTextOrNull()?.takeIf(String::isNotBlank)?.let { anime.title = anime.title.ifBlank { it } }
        detail["overview"]?.asTextOrNull()?.let { anime.description = it }
        detail["poster_path"]?.asTextOrNull()?.let { anime.thumbnail_url = imageUrl(it) }
        detail["genres"]?.asJsonArrayOrNull()?.let { genres ->
            anime.genre = genres.mapNotNull {
                it.asJsonObjectOrNull()?.get("name")?.asTextOrNull()
            }.joinToString(", ")
        }

        anime.status = when {
            ref.type == TYPE_MOVIE -> SAnime.COMPLETED
            detail["isFinish"]?.asJsonPrimitiveOrNull()?.booleanOrNull == true -> SAnime.COMPLETED
            else -> SAnime.ONGOING
        }

        return anime
    }

    override fun animeDetailsRequest(anime: SAnime): Request = throw UnsupportedOperationException()

    override fun animeDetailsParse(response: Response): SAnime = throw UnsupportedOperationException()

    // ============================== Episodes ==============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val ref = anime.url.toRef()

        if (ref.type == TYPE_MOVIE) {
            return listOf(
                SEpisode.create().apply {
                    name = "Película"
                    episode_number = 1F
                    url = listOf(TYPE_MOVIE, ref.slug, ref.id).toRefString()
                    date_upload = 0L
                },
            )
        }

        val detailResult = try {
            executeQuery(SEASONS_QUERY, mapOf("slug" to ref.slug))
        } catch (e: Exception) {
            // Si algun campo Int trae un decimal, pedimos solo el id y asumimos una temporada.
            if (!e.message.orEmpty().contains("Int cannot represent")) throw e
            executeQuery(SEASONS_MIN_QUERY, mapOf("slug" to ref.slug))
        }
        val detail = detailResult["detailDorama"]?.asJsonObjectOrNull() ?: return emptyList()
        val serieId = ref.id.ifBlank { detail["_id"]?.asTextOrNull().orEmpty() }
        if (serieId.isBlank()) return emptyList()

        val seasonNumbers = detail["seasons"]?.asJsonArrayOrNull()
            ?.mapNotNull {
                it.asJsonObjectOrNull()?.get("season_number")
                    ?.asJsonPrimitiveOrNull()?.content?.toFloatOrNull()?.toInt()
            }
            ?.ifEmpty { listOf(1) }
            ?: listOf(1)
        val episodes = mutableListOf<SEpisode>()

        seasonNumbers.forEach { seasonNumber ->
            var page = 1

            while (page <= MAX_EPISODE_PAGES) {
                val (items, hasNext) = fetchEpisodeItems(serieId, seasonNumber, page) ?: break
                if (items.isEmpty()) break

                for (itemObj in items) {
                    val item = itemObj.asJsonObjectOrNull() ?: continue
                    val id = item["_id"]?.asTextOrNull() ?: continue
                    val slug = item["slug"]?.asTextOrNull().orEmpty()
                    val title = item["name_es"]?.asTextOrNull()
                        ?.takeIf(String::isNotBlank)
                        ?: item["name"]?.asTextOrNull()
                        ?: "Episodio"
                    val number = item["episode_number"]?.asJsonPrimitiveOrNull()?.content?.toFloatOrNull()
                        ?: parseEpisodeNumber(title)

                    episodes.add(
                        SEpisode.create().apply {
                            name = "T${seasonNumber}E${number.toInt()} - $title"
                            episode_number = number
                            date_upload = item["air_date"]?.asJsonPrimitiveOrNull()?.content?.toLongOrNull() ?: 0L
                            url = listOf(TYPE_EPISODE, ref.slug, id, slug).toRefString()
                        },
                    )
                }

                if (!hasNext || items.size < EPISODE_LIMIT) break
                page++
            }
        }

        return episodes
    }

    private suspend fun fetchEpisodeItems(
        serieId: String,
        season: Int,
        page: Int,
    ): Pair<List<JsonElement>, Boolean>? {
        val variables = mapOf("id" to serieId, "season" to season, "page" to page)
        val result = try {
            executeQuery(EPISODES_QUERY, variables)
        } catch (e: Exception) {
            // Algunos titulos tienen numeros decimales en campos Int: reintentamos sin esos campos.
            if (!e.message.orEmpty().contains("Int cannot represent")) throw e
            executeQuery(EPISODES_MIN_QUERY, variables)
        }
        val connection = result["paginationEpisode"]?.asJsonObjectOrNull() ?: return null
        val items = connection["items"]?.asJsonArrayOrNull() ?: return null
        val hasNext = connection["pageInfo"]?.asJsonObjectOrNull()
            ?.get("hasNextPage")?.asJsonPrimitiveOrNull()?.booleanOrNull ?: false
        return items to hasNext
    }

    private fun parseEpisodeNumber(title: String): Float = EPISODE_NUMBER_REGEX.find(title)?.groupValues?.getOrNull(2)?.toFloatOrNull() ?: 0F

    override fun episodeListRequest(anime: SAnime): Request = throw UnsupportedOperationException()

    override fun episodeListParse(response: Response): List<SEpisode> = throw UnsupportedOperationException()

    // ============================ Video links =============================

    override suspend fun getVideoList(episode: SEpisode): List<Video> {
        val ref = episode.url.toRef()

        // El sitio sirve parte de los servidores en el HTML del episodio
        // (initialLinks) y el resto en GraphQL. Usamos las dos fuentes, como
        // hacía el flujo original, para no perder servidores disponibles.
        val htmlLinks = if (ref.type == TYPE_MOVIE) {
            emptyList()
        } else {
            runCatching { extractLinksFromHtml(getEpisodeUrl(episode)) }
                .getOrDefault(emptyList())
        }
        val apiLinks = runCatching { fetchLinksFromApi(ref) }.getOrDefault(emptyList())
        val links = (htmlLinks + apiLinks).distinctBy { it.url }
        if (links.isEmpty()) return emptyList()

        // Los servidores se resuelven en paralelo: Primeload/Byse pueden tardar
        // decenas de segundos y, en serie, bloqueaban al resto (lista vacía).
        val resolved = coroutineScope {
            links.map { link ->
                async(Dispatchers.IO) {
                    val rawUrl = link.url
                    val server = link.server
                    val lang = languageLabel(link.lang)
                    val subs = link.subtitles.joinToString("/")
                        .takeIf(String::isNotBlank)
                        ?.let { " [Sub $it]" }
                        .orEmpty()
                    val prefix = "$lang$subs · "

                    val produced = runCatching {
                        val embedUrl = decodeEmbedUrl(rawUrl)
                        val host = embedUrl.toHttpUrl().host
                        val found = when (server) {
                            "1230" -> VoeNewExtractor(client, json).videosFromUrl(embedUrl, prefix)
                            "7286" -> DoodExtractor(client).videosFromUrl(embedUrl, prefix + "Dood")
                            "958695" -> ByseExtractor(client, json).videosFromUrl(embedUrl, prefix + "Filemoon")
                            "4721" -> PrimeloadExtractor(client, json).videosFromUrl(embedUrl, prefix)
                            "38585" -> videosFromStreamwish(embedUrl, prefix)
                            "576857" -> VidHideExtractor(client, embedHeaders)
                                .videosFromUrl(embedUrl) { "$prefix$it" }
                            "0807" -> StreamlareExtractor(client).videosFromUrl(embedUrl, prefix)
                            "55532" -> VudeoExtractor(client).videosFromUrl(embedUrl, prefix)
                            "85740" -> DailymotionExtractor(client, embedHeaders).videosFromUrl(embedUrl, prefix)
                            "14463" -> UpstreamExtractor(client).videosFromUrl(embedUrl, prefix)
                            "1234" -> Mp4uploadExtractor(client).videosFromUrl(embedUrl, embedHeaders, prefix)
                            "1233" -> UqloadExtractor(client).videosFromUrl(embedUrl, prefix)
                            "8309" -> StreamTapeExtractor(client).videosFromUrl(embedUrl, prefix)
                            "3889" -> MixDropExtractor(client).videosFromUrl(embedUrl, prefix = prefix)
                            "1113" -> OkruExtractor(client).videosFromUrl(embedUrl, prefix)
                            else -> when {
                                host.contains("do7go") || host.contains("dood") ->
                                    DoodExtractor(client).videosFromUrl(embedUrl, prefix + "Dood")

                                host.contains("voe") ->
                                    VoeNewExtractor(client, json).videosFromUrl(embedUrl, prefix)

                                host.contains("byse") ->
                                    ByseExtractor(client, json).videosFromUrl(embedUrl, prefix + "Filemoon")

                                host.contains("filemoon") || host.contains("moonplayer") ->
                                    FilemoonExtractor(client).videosFromUrl(embedUrl, prefix, embedHeaders)

                                host.contains("primeload") ->
                                    PrimeloadExtractor(client, json).videosFromUrl(embedUrl, prefix)

                                host.contains("vudeo") ->
                                    VudeoExtractor(client).videosFromUrl(embedUrl, prefix)

                                host.contains("mixdrop") || host.contains("mxdrop") ->
                                    MixDropExtractor(client).videosFromUrl(embedUrl, prefix = prefix)

                                host.contains("ghbrisk") ->
                                    videosFromStreamwish(embedUrl, prefix)

                                host.contains("streamwish") || host.contains("wishembed") ||
                                    host.contains("strwish") || host.contains("filelions") ->
                                    StreamWishExtractor(client, embedHeaders)
                                        .videosFromUrl(embedUrl) { "$prefix$it" }

                                host.contains("vidhide") || host.contains("callistanise") ||
                                    host.contains("ahvsh") || host.contains("streamhide") ->
                                    VidHideExtractor(client, embedHeaders).videosFromUrl(embedUrl) { "$prefix$it" }

                                host.contains("yourupload") || host.contains("yourup") ->
                                    YourUploadExtractor(client).videoFromUrl(embedUrl, embedHeaders, prefix = prefix)

                                host.contains("burstcloud") || host.contains("burst") ->
                                    BurstCloudExtractor(client).videoFromUrl(embedUrl, embedHeaders, prefix = prefix)

                                host.contains("fastream") ->
                                    FastreamExtractor(client, embedHeaders).videosFromUrl(embedUrl, prefix)

                                host.contains("streamlare") ->
                                    StreamlareExtractor(client).videosFromUrl(embedUrl, prefix)

                                host.contains("streamtape") || host.contains("stape") ->
                                    StreamTapeExtractor(client).videosFromUrl(embedUrl, prefix)

                                host.contains("upstream") ->
                                    UpstreamExtractor(client).videosFromUrl(embedUrl, prefix)

                                host.contains("dailymotion") ->
                                    DailymotionExtractor(client, embedHeaders).videosFromUrl(embedUrl, prefix)

                                host.contains("mp4upload") ->
                                    Mp4uploadExtractor(client).videosFromUrl(embedUrl, embedHeaders, prefix)

                                host.contains("uqload") ->
                                    UqloadExtractor(client).videosFromUrl(embedUrl, prefix)

                                host.contains("ok.ru") || host.contains("okru") ->
                                    OkruExtractor(client).videosFromUrl(embedUrl, prefix)

                                else -> emptyList()
                            }
                        }

                        if (found.isEmpty()) {
                            // Los hosts cambian de dominio mediante redirecciones JS y los
                            // extractores antiguos se quedan sin vídeos. Seguimos esas
                            // redirecciones y buscamos el medio directamente.
                            resolveGenericVideos(embedUrl, prefix).second
                        } else {
                            found
                        }
                    }.onFailure {
                        // No añadimos entradas WebView: en Aniyomi 0.18 un vídeo con
                        // videoUrl nulo se convierte en "null" y el reproductor marca
                        // todas las opciones como error ("No available videos").
                    }.getOrDefault(emptyList())

                    link to produced
                }
            }.awaitAll()
        }

        val preferred = preferences.getString(PREF_PREFERRED_SERVER, PREF_SERVER_AUTO).orEmpty()
        if (preferred == PREF_SERVER_AUTO) {
            return resolved.flatMap { it.second }
        }

        // Orden estable: los enlaces del servidor preferido pasan al principio
        // y el resto conserva el orden original.
        return resolved
            .sortedBy { (link, _) -> if (link.server == preferred) 0 else 1 }
            .flatMap { it.second }
    }

    private fun fetchLinksFromApi(ref: MediaRef): List<LinkInfo> {
        val data = executeQuery(
            if (ref.type == TYPE_MOVIE) MOVIE_LINKS_QUERY else EPISODE_LINKS_QUERY,
            mapOf("id" to ref.id),
        )
        val root = data[
            if (ref.type == TYPE_MOVIE) "getMovieLinks" else "getEpisodeLinks",
        ]?.asJsonObjectOrNull() ?: return emptyList()
        val array = root["links_online"]?.asJsonArrayOrNull() ?: return emptyList()
        return array.mapNotNull { element ->
            element.asJsonObjectOrNull()?.let(::linkInfoFrom)
        }
    }

    /**
     * Next.js guarda los enlaces del episodio en un chunk de
     * self.__next_f.push. El bloque se llama initialLinks y contiene
     * servidores que GraphQL no devuelve, así que lo leemos directamente.
     */
    private fun extractLinksFromHtml(pageUrl: String): List<LinkInfo> {
        val html = client.newCall(GET(pageUrl, headers = embedHeaders))
            .execute().use { it.body.string() }
        val result = mutableListOf<LinkInfo>()

        NEXT_DATA_CHUNK_REGEX.findAll(html).forEach { match ->
            val unescaped = runCatching {
                (json.parseToJsonElement("\"${match.groupValues[1]}\"") as? JsonPrimitive)?.content
            }.getOrNull() ?: return@forEach

            val payload = runCatching {
                val colon = unescaped.indexOf(':')
                if (colon < 0) {
                    null
                } else {
                    json.parseToJsonElement(unescaped.substring(colon + 1))
                }
            }.getOrNull() ?: return@forEach

            val array = findJsonArray(payload, "initialLinks")
                ?: findJsonArray(payload, "links_online")
                ?: return@forEach

            array.forEach { element ->
                element.asJsonObjectOrNull()?.let(::linkInfoFrom)?.let(result::add)
            }
        }

        return result.distinctBy { it.url }
    }

    private fun findJsonArray(element: JsonElement?, key: String): JsonArray? {
        if (element == null) return null
        if (element is JsonObject) {
            element[key]?.asJsonArrayOrNull()?.let { return it }
            for (value in element.values) {
                findJsonArray(value, key)?.let { return it }
            }
        } else if (element is JsonArray) {
            for (value in element) {
                findJsonArray(value, key)?.let { return it }
            }
        }
        return null
    }

    private fun linkInfoFrom(link: JsonObject): LinkInfo? {
        val url = link["link"]?.asTextOrNull()?.takeIf(String::isNotBlank) ?: return null
        val subtitles = link["subtitles"]?.asJsonArrayOrNull()
            ?.mapNotNull { it.asJsonObjectOrNull()?.get("language_code")?.asTextOrNull() }
            ?.filter(String::isNotBlank)
            ?.distinct()
            .orEmpty()
        return LinkInfo(
            server = link["server"]?.asJsonPrimitiveOrNull()?.content.orEmpty(),
            lang = link["lang"]?.asJsonPrimitiveOrNull()?.content,
            url = url,
            subtitles = subtitles,
        )
    }

    // =============================== Utilities ============================

    private suspend fun fetchPage(
        page: Int,
        query: String,
        filters: AnimeFilterList,
        sort: String,
    ): AnimesPage {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val typeIndex = (filterList.find { it is TypeFilter } as? TypeFilter)?.state ?: 0
        val isSearch = query.isNotBlank()

        val data: JsonObject
        val rootKey: String

        when (typeIndex) {
            TYPE_INDEX_MOVIE -> {
                rootKey = if (isSearch) "searchFullMovies" else "paginationMovie"
                data = executeQuery(
                    if (isSearch) MOVIE_SEARCH_QUERY else MOVIE_PAGE_QUERY,
                    if (isSearch) {
                        mapOf("input" to query, "page" to page, "sort" to sort)
                    } else {
                        mapOf("page" to page, "sort" to sort)
                    },
                )
            }

            TYPE_INDEX_VARIETY -> {
                rootKey = if (isSearch) "searchFullDoramas" else "paginationDorama"
                data = executeQuery(
                    if (isSearch) DORAMA_SEARCH_QUERY else DORAMA_PAGE_QUERY,
                    if (isSearch) {
                        mapOf("input" to query, "isTVShow" to true, "page" to page, "sort" to sort)
                    } else {
                        mapOf("page" to page, "isTVShow" to true, "sort" to sort)
                    },
                )
            }

            else -> {
                rootKey = if (isSearch) "searchFullDoramas" else "paginationDorama"
                data = executeQuery(
                    if (isSearch) DORAMA_SEARCH_QUERY else DORAMA_PAGE_QUERY,
                    if (isSearch) {
                        mapOf("input" to query, "isTVShow" to false, "page" to page, "sort" to sort)
                    } else {
                        mapOf("page" to page, "isTVShow" to false, "sort" to sort)
                    },
                )
            }
        }

        val connection = data[rootKey]?.asJsonObjectOrNull() ?: return AnimesPage(emptyList(), false)
        val hasNext = connection["pageInfo"]?.asJsonObjectOrNull()
            ?.get("hasNextPage")?.asJsonPrimitiveOrNull()?.booleanOrNull ?: false
        val animeList = connection["items"]?.asJsonArrayOrNull()?.mapNotNull { item ->
            val obj = item.asJsonObjectOrNull() ?: return@mapNotNull null
            val slug = obj["slug"]?.asTextOrNull() ?: return@mapNotNull null
            SAnime.create().apply {
                title = obj["name_es"]?.asTextOrNull()
                    ?.takeIf(String::isNotBlank)
                    ?: obj["name"]?.asTextOrNull()
                    ?: slug
                url = listOf(
                    when (typeIndex) {
                        TYPE_INDEX_MOVIE -> TYPE_MOVIE
                        TYPE_INDEX_VARIETY -> TYPE_VARIETY
                        else -> TYPE_DORAMA
                    },
                    slug,
                    obj["_id"]?.asTextOrNull().orEmpty(),
                ).toRefString()
                thumbnail_url = obj["poster_path"]?.asTextOrNull()?.let(::imageUrl).orEmpty()
            }
        } ?: emptyList()

        return AnimesPage(animeList, hasNext)
    }

    private fun executeQuery(query: String, variables: Map<String, Any?>): JsonObject {
        val body = buildJsonObject {
            put("query", query)
            put(
                "variables",
                buildJsonObject {
                    variables.forEach { (key, value) -> put(key, value.toJsonElement()) }
                },
            )
        }.toString().toRequestBody("application/json".toMediaType())

        val result = client.newCall(POST(API_URL, body = body, headers = apiHeaders)).execute().use { response ->
            json.parseToJsonElement(response.body.string()).asJsonObjectOrNull()
                ?: throw Exception("Respuesta GraphQL inválida")
        }

        val errorsArray = result["errors"]?.asJsonArrayOrNull()
        if (!errorsArray.isNullOrEmpty()) {
            val message = errorsArray.joinToString {
                it.asJsonObjectOrNull()?.get("message")?.asTextOrNull().orEmpty()
            }
            throw Exception("Doramasflix GraphQL: $message")
        }

        return result["data"]?.asJsonObjectOrNull() ?: throw Exception("Respuesta GraphQL vacía")
    }

    private fun Any?.toJsonElement(): JsonElement = when (this) {
        null -> JsonNull
        is String -> JsonPrimitive(this)
        is Number -> JsonPrimitive(this)
        is Boolean -> JsonPrimitive(this)
        is Map<*, *> -> buildJsonObject {
            this@toJsonElement.forEach { (key, value) ->
                put(key.toString(), value.toJsonElement())
            }
        }
        is Iterable<*> -> buildJsonArray {
            this@toJsonElement.forEach { add(it.toJsonElement()) }
        }
        else -> JsonPrimitive(toString())
    }

    private fun decodeEmbedUrl(tokenUrl: String): String {
        val token = tokenUrl.substringAfterLast("/")
        val payload = String(Base64.decode(token.split(".")[1], Base64.URL_SAFE or Base64.NO_WRAP))
        val encoded = json.parseToJsonElement(payload).asJsonObjectOrNull()?.get("link")?.asTextOrNull()
            ?: throw Exception("Token sin enlace")
        val url = b64UrlDecode(encoded)
        return when {
            url.startsWith("//") -> "https:$url"
            url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true) -> url
            url.contains(".") -> "https://$url"
            else -> throw Exception("URL de video no valida: $url")
        }
    }

    private fun b64UrlDecode(value: String): String {
        val padded = value.replace('-', '+').replace('_', '/').let {
            it + "=".repeat((4 - it.length % 4) % 4)
        }
        return String(Base64.decode(padded, Base64.URL_SAFE or Base64.NO_WRAP))
    }

    /**
     * Muchos hosts (VOE, Dood, Filemoon, etc.) ya no sirven el reproductor en
     * el dominio del token, sino que redirigen con JavaScript a otro dominio.
     * Seguimos esa redirección y buscamos una URL de media directa antes de
     * caer en el WebView.
     */
    private fun resolveGenericVideos(startUrl: String, prefix: String): Pair<String, List<Video>> {
        var url = startUrl
        var page = fetchEmbedPage(url) ?: return startUrl to emptyList()

        repeat(3) {
            val next = JS_REDIRECT_REGEX.find(page)?.groupValues?.getOrNull(1)
                ?.let { url.toHttpUrl().resolve(it)?.toString() }
                ?: return url to mediaVideos(page, url, prefix)
            if (next == url) return url to mediaVideos(page, url, prefix)
            url = next
            page = fetchEmbedPage(url) ?: return url to emptyList()
        }

        return url to mediaVideos(page, url, prefix)
    }

    private fun fetchEmbedPage(url: String): String? = runCatching {
        client.newCall(GET(url, headers = embedHeaders)).execute().use { it.body.string() }
    }.getOrNull()

    private fun mediaVideos(page: String, pageUrl: String, prefix: String): List<Video> {
        val origin = pageUrl.toHttpUrl().let { "${it.scheme}://${it.host}" }
        val referer = Headers.headersOf("Referer", pageUrl, "Origin", origin)
        return MEDIA_URL_REGEX.findAll(page)
            .map { it.value }
            .distinct()
            .filterNot { it.contains("test-videos.co.uk", ignoreCase = true) }
            .map { mediaUrl ->
                Video(
                    mediaUrl,
                    prefix + mediaUrl.substringAfterLast('/').substringBefore('?'),
                    mediaUrl,
                    headers = referer,
                )
            }
            .toList()
    }

    /**
     * Reproduce exactamente lo que hace el botón "Aceptar y continuar" del
     * wrapper de embedshortener.co: una server action de Next.js que recibe
     * el token y devuelve el iframe real. Es el mismo patrón para todos los
     * servidores, así que sirve como fallback universal cuando no hay
     * extractor directo.
     */
    private fun resolvePlayerUrl(tokenUrl: String, fallback: String): String {
        val token = tokenUrl.substringAfterLast("/")
        if (token.isBlank() || !tokenUrl.contains("embedshortener.co")) return fallback

        return runCatching {
            val body = buildJsonArray { add(JsonPrimitive(token)) }.toString()
                .toRequestBody("text/plain;charset=UTF-8".toMediaType())
            val actionHeaders = Headers.headersOf(
                "Accept", "text/x-component",
                "Content-Type", "text/plain;charset=UTF-8",
                "Next-Action", DECODE_PLAYER_TOKEN_ACTION,
                "Origin", EMBEDSHORTENER_URL,
                "Referer", tokenUrl,
            )
            val response = client.newCall(POST(tokenUrl, body = body, headers = actionHeaders))
                .execute().use { it.body.string() }
            IFRAME_URL_REGEX.find(response)?.groupValues?.getOrNull(1)
                ?.takeIf { it.startsWith("http", ignoreCase = true) }
                ?: fallback
        }.getOrDefault(fallback)
    }

    private fun videosFromStreamwish(url: String, prefix: String): List<Video> {
        val page = client.newCall(GET(url, headers = embedHeaders)).execute().use { it.body.string() }
        val script = PACKED_SCRIPT_REGEX.find(page)?.value ?: page
        val unpacked = if (script.contains("eval(function(p,a,c")) unpackPacked(script) else script
        val masterUrl = HLS_LINK_REGEX.findAll(unpacked)
            .map { it.groupValues[1] }
            .filter { it.contains(".m3u8") || it.contains("/stream/") || it.contains("master") }
            .mapNotNull { raw -> url.toHttpUrl().resolve(raw)?.toString() }
            .distinct()
            .sortedBy { candidate ->
                when {
                    candidate.contains("/stream/") -> 0
                    candidate.contains("hls2") -> 1
                    else -> 2
                }
            }
            .firstOrNull() ?: return emptyList()
        return listOf(
            Video(
                masterUrl,
                prefix + "StreamWish",
                masterUrl,
                headers = Headers.headersOf(
                    "Referer",
                    url,
                    "Origin",
                    baseUrl,
                ),
            ),
        )
    }

    private fun videosFromPacked(url: String, prefix: String): List<Video> {
        val page = client.newCall(GET(url, headers = apiHeaders)).execute().use { it.body.string() }
        val script = PACKED_SCRIPT_REGEX.find(page)?.value ?: return emptyList()
        val unpacked = unpackPacked(script)

        return FILE_URL_REGEX.findAll(unpacked)
            .map { it.groupValues[1] }
            .distinct()
            .filter { it.startsWith("http") }
            .mapIndexed { index, videoUrl ->
                val referer = "https://${videoUrl.toHttpUrl().host}/"
                Video(
                    videoUrl,
                    "$prefix${videoUrl.substringAfterLast('/').substringBefore('?')} (${index + 1})",
                    videoUrl,
                    headers = Headers.headersOf("Referer", referer),
                )
            }
            .toList()
    }

    private fun unpackPacked(script: String): String {
        val args = PACKED_ARGS_REGEX.find(script) ?: return script
        val data = jsUnescape(args.groupValues[1])
        val radix = args.groupValues[2].toIntOrNull() ?: 36
        val dictionary = jsUnescape(args.groupValues[3]).split('|')
        return WORD_REGEX.replace(data) { match ->
            val index = parseRadix(match.value, radix)
            dictionary.getOrNull(index)?.takeIf(String::isNotEmpty) ?: match.value
        }
    }

    private fun jsUnescape(value: String): String = value.replace("\\'", "'").replace("\\\\", "\\")

    private fun parseRadix(value: String, radix: Int): Int {
        var result = 0
        for (char in value) {
            val digit = when {
                char in '0'..'9' -> char - '0'
                char in 'a'..'z' -> char - 'a' + 10
                else -> char - 'A' + 36
            }
            result = result * radix + digit
        }
        return result
    }

    private fun languageLabel(code: String?): String = when (code) {
        "36" -> "ENG"
        "37" -> "CAST"
        "38" -> "LAT"
        "192" -> "SUB"
        "1327" -> "PORT"
        "13109" -> "COR"
        "13110" -> "JAP"
        "13111" -> "MAN"
        "13112" -> "TAI"
        "13113" -> "FIL"
        "13114" -> "IND"
        "343422" -> "VIET"
        null -> "Video"
        else -> "Lang $code"
    }

    private fun imageUrl(path: String): String = if (path.startsWith("http")) path else "$IMAGE_URL$path"

    private fun JsonElement?.asTextOrNull(): String? = (this as? JsonPrimitive)?.content

    private fun JsonElement?.asJsonObjectOrNull(): JsonObject? = this as? JsonObject

    private fun JsonElement?.asJsonArrayOrNull(): JsonArray? = this as? JsonArray

    private fun JsonElement?.asJsonPrimitiveOrNull(): JsonPrimitive? = this as? JsonPrimitive

    private fun List<String>.toRefString(): String = joinToString("|")

    private fun String.toRef(): MediaRef {
        val parts = split("|", limit = 4)
        return MediaRef(
            type = parts.getOrNull(0) ?: TYPE_DORAMA,
            slug = parts.getOrNull(1).orEmpty(),
            id = parts.getOrNull(2).orEmpty(),
            extra = parts.getOrNull(3).orEmpty(),
        )
    }

    private data class MediaRef(
        val type: String,
        val slug: String,
        val id: String,
        val extra: String = "",
    )

    private data class LinkInfo(
        val server: String,
        val lang: String?,
        val url: String,
        val subtitles: List<String> = emptyList(),
    )

    companion object {
        private const val PREF_PREFERRED_SERVER = "preferred_server"
        private const val PREF_SERVER_AUTO = ""

        private val PREFERRED_SERVER_NAMES = listOf(
            "Automático (sin preferencia)",
            "VOE",
            "Filemoon",
            "Primeload",
            "Dood",
            "StreamWish",
            "MixDrop",
        )

        private val PREFERRED_SERVER_VALUES = listOf(
            PREF_SERVER_AUTO,
            "1230",
            "958695",
            "4721",
            "7286",
            "38585",
            "3889",
        )

        private const val HOST = "doramasflix.io"
        private const val API_URL = "https://user-api.fluxcedene.net/graphql"
        private const val IMAGE_URL = "https://image.tmdb.org/t/p/w780"
        private const val APP_ID = "com.asiapp.doramasgo"
        private const val EMBEDSHORTENER_URL = "https://embedshortener.co"
        private const val DECODE_PLAYER_TOKEN_ACTION = "40845ac7230f2132e916a0a6cab98560f430182c88"

        private val SERVER_NAMES = mapOf(
            "4721" to "Primeload",
            "576857" to "VidHide",
            "754645645" to "Wolfstream",
            "958695" to "Filemoon",
            "38585" to "StreamWish",
            "0807" to "Streamlare",
            "0808" to "VIP",
            "55532" to "Vudeo",
            "765758" to "Amazon",
            "453634" to "Mega",
            "85740" to "Dailymotion",
            "1999" to "HD+",
            "2671" to "Mystream",
            "1239" to "StreamSB",
            "1238" to "ED Movil",
            "1237" to "ED HD",
            "14463" to "UpStream",
            "1234" to "Mp4Upload",
            "1233" to "Uqload",
            "1230" to "Voe",
            "8309" to "Streamtape",
            "7286" to "Dood",
            "3889" to "MixDrop",
            "1113" to "Ok.ru",
        )

        private const val TYPE_DORAMA = "dorama"
        private const val TYPE_VARIETY = "variety"
        private const val TYPE_MOVIE = "movie"
        private const val TYPE_EPISODE = "episode"

        private const val TYPE_INDEX_MOVIE = 1
        private const val TYPE_INDEX_VARIETY = 2

        private const val SORT_POPULAR = "POPULARITY_DESC"
        private const val SORT_LATEST = "_ID_DESC"

        private const val EPISODE_LIMIT = 100
        private const val MAX_EPISODE_PAGES = 20

        private val WORD_REGEX = Regex("[0-9A-Za-z]+")
        private val EPISODE_NUMBER_REGEX = Regex("""(\d+)[xX](\d+(?:\.\d+)?)""")
        private val PACKED_SCRIPT_REGEX = Regex(
            "eval\\(function\\(p,a,c,k,e,d\\).*?</script>",
            RegexOption.DOT_MATCHES_ALL,
        )
        private val FILE_URL_REGEX = Regex("""file\s*:\s*["']([^"']+)["']""")
        private val HLS_LINK_REGEX = Regex("""hls\d+["']?\s*:\s*["']([^"']+)["']""")
        private val IFRAME_URL_REGEX = Regex("\"iframeUrl\"\\s*:\\s*\"([^\"]+)\"")
        private val JS_REDIRECT_REGEX = Regex(
            """(?:window\.)?location\.(?:href\s*=\s*|replace\()\s*['"](https?[^'"]+)['"]""",
        )
        private val MEDIA_URL_REGEX = Regex(
            """https?://[^\s"'<>()]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>()]*)?""",
            RegexOption.IGNORE_CASE,
        )
        private val PACKED_ARGS_REGEX = Regex(
            """\('((?:\\.|[^'\\])*)',\s*(\d+),\s*\d+,\s*'((?:\\.|[^'\\])*)'\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL,
        )
        private val NEXT_DATA_CHUNK_REGEX = Regex(
            """self\.__next_f\.push\(\[1,"((?:\\.|[^"\\])*)"\]\)""",
            RegexOption.DOT_MATCHES_ALL,
        )

        private val DORAMA_PAGE_QUERY = """
            query Q(${'$'}page: Int, ${'$'}isTVShow: Boolean, ${'$'}sort: SortDorama) {
              paginationDorama(page: ${'$'}page, limit: 24, sort: ${'$'}sort, filter: { isTVShow: ${'$'}isTVShow }) {
                pageInfo { hasNextPage }
                items { _id slug name name_es poster_path }
              }
            }
        """.trimIndent()

        private val MOVIE_PAGE_QUERY = """
            query Q(${'$'}page: Int, ${'$'}sort: SortMovie) {
              paginationMovie(page: ${'$'}page, limit: 24, sort: ${'$'}sort) {
                pageInfo { hasNextPage }
                items { _id slug name name_es poster_path }
              }
            }
        """.trimIndent()

        private val DORAMA_SEARCH_QUERY = """
            query Q(${'$'}input: String!, ${'$'}isTVShow: Boolean, ${'$'}page: Int, ${'$'}sort: SortDorama) {
              searchFullDoramas(
                input: ${'$'}input
                filter: { isTVShow: ${'$'}isTVShow }
                page: ${'$'}page
                perPage: 24
                sort: ${'$'}sort
              ) {
                pageInfo { hasNextPage }
                items { _id slug name name_es poster_path }
              }
            }
        """.trimIndent()

        private val MOVIE_SEARCH_QUERY = """
            query Q(${'$'}input: String!, ${'$'}page: Int, ${'$'}sort: SortMovie) {
              searchFullMovies(input: ${'$'}input, page: ${'$'}page, perPage: 24, sort: ${'$'}sort) {
                pageInfo { hasNextPage }
                items { _id slug name name_es poster_path }
              }
            }
        """.trimIndent()

        private val DORAMA_DETAIL_QUERY = """
            query Q(${'$'}slug: String!) {
              detailDorama(filter: { slug: ${'$'}slug }) {
                _id
                name
                name_es
                overview
                poster_path
                isFinish
                genres { name }
              }
            }
        """.trimIndent()

        private val SEASONS_QUERY = """
            query Q(${'$'}slug: String!) {
              detailDorama(filter: { slug: ${'$'}slug }) {
                _id
                seasons { season_number }
              }
            }
        """.trimIndent()

        private val SEASONS_MIN_QUERY = """
            query Q(${'$'}slug: String!) {
              detailDorama(filter: { slug: ${'$'}slug }) { _id }
            }
        """.trimIndent()

        private val MOVIE_DETAIL_QUERY = """
            query Q(${'$'}slug: String!) {
              detailMovie(filter: { slug: ${'$'}slug }) {
                _id
                name
                name_es
                overview
                poster_path
                genres { name }
              }
            }
        """.trimIndent()

        private val EPISODES_QUERY = """
            query Q(${'$'}id: ID!, ${'$'}season: Int, ${'$'}page: Int) {
              paginationEpisode(
                page: ${'$'}page
                limit: 100
                sort: NUMBER_ASC
                filter: { serie_id: ${'$'}id, season_number: ${'$'}season }
              ) {
                pageInfo { hasNextPage }
                items { _id slug episode_number name name_es air_date }
              }
            }
        """.trimIndent()

        private val EPISODES_MIN_QUERY = """
            query Q(${'$'}id: ID!, ${'$'}season: Int, ${'$'}page: Int) {
              paginationEpisode(
                page: ${'$'}page
                limit: 100
                sort: NUMBER_ASC
                filter: { serie_id: ${'$'}id, season_number: ${'$'}season }
              ) {
                pageInfo { hasNextPage }
                items { _id slug name name_es air_date }
              }
            }
        """.trimIndent()

        private val EPISODE_LINKS_QUERY = """
            query Q(${'$'}id: ID!) {
              getEpisodeLinks(id: ${'$'}id, app: "$APP_ID") {
                links_online { server lang link is_recommended subtitles { language_code type } }
              }
            }
        """.trimIndent()

        private val MOVIE_LINKS_QUERY = """
            query Q(${'$'}id: ID!) {
              getMovieLinks(id: ${'$'}id, app: "$APP_ID") {
                links_online { server lang link is_recommended subtitles { language_code type } }
              }
            }
        """.trimIndent()
    }
}
