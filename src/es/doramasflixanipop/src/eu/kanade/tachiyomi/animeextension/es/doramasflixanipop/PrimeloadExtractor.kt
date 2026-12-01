package eu.kanade.tachiyomi.animeextension.es.doramasflixanipop

import eu.kanade.tachiyomi.animesource.model.Video
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PrimeloadExtractor(private val client: OkHttpClient, private val json: Json) {

    fun videosFromUrl(embedUrl: String, prefix: String): List<Video> {
        val code = embedUrl.toHttpUrl().pathSegments.last { it.isNotBlank() }
        val session = PrimeloadSession(client, json, code)
        session.initialize()
        val id = PrimeloadProxy.register(session)

        return session.sources.mapIndexed { index, source ->
            val obj = source.jsonObject
            val label = obj["label"]?.jsonPrimitive?.content
                ?: obj["resolution"]?.jsonPrimitive?.content
                ?: "${index + 1}"
            val url = "${PrimeloadProxy.baseUrl()}/$id/master.m3u8"
            Video(
                url,
                "$prefix Primeload $label",
                url,
                headers = Headers.headersOf("Origin", SITE_ORIGIN, "Referer", "$SITE_ORIGIN/"),
            )
        }
    }

    companion object {
        const val SITE_ORIGIN = "https://primeload.co"
    }
}

private class PrimeloadSession(
    private val client: OkHttpClient,
    private val json: Json,
    private val code: String,
) {
    private val cookies = LinkedHashMap<String, String>()
    private val apiHeaders = Headers.headersOf(
        "User-Agent", USER_AGENT,
        "Accept", "application/json, text/plain, */*",
        "Origin", PrimeloadExtractor.SITE_ORIGIN,
        "Referer", "${PrimeloadExtractor.SITE_ORIGIN}/embed/$code",
        "x-requested-with", "XMLHttpRequest",
    )

    var sources: List<kotlinx.serialization.json.JsonElement> = emptyList()
        private set

    private var cdnOrigin = ""
    private var masterPath = ""
    private var ticket = ""
    private var fingerprint = ""
    private var sessionId = ""
    private var socket: WebSocket? = null
    private var connected = CountDownLatch(1)
    private val ack = AtomicInteger()
    private val tokenQueues = ConcurrentHashMap<Int, LinkedBlockingQueue<String>>()

    fun initialize() {
        get("${PrimeloadExtractor.SITE_ORIGIN}/embed/$code")
        val bootstrapText = post(
            "${PrimeloadExtractor.SITE_ORIGIN}/api/v1/stream/bootstrap",
            buildJsonObject { put("embed_token", code) }.toString(),
        )
        val bootstrap = json.parseToJsonElement(bootstrapText).jsonObject
        sessionId = bootstrap["session_id"]?.jsonPrimitive?.content.orEmpty()
        val nonce = bootstrap["nonce"]?.jsonPrimitive?.content.orEmpty()
        val tasks = bootstrap["challenge"]?.jsonObject?.get("tasks")?.jsonArray.orEmpty()

        val responses = buildJsonArray {
            tasks.forEach { task ->
                when (task.jsonObject["type"]?.jsonPrimitive?.content) {
                    "dom_measurement" -> {
                        val style = task.jsonObject["style"]?.jsonPrimitive?.content.orEmpty()
                        val match = Regex("""width:([\d.]+)px;height:([\d.]+)px""").find(style)
                        add(
                            buildJsonObject {
                                put("w", match?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: 100.0)
                                put("h", match?.groupValues?.getOrNull(2)?.toDoubleOrNull() ?: 100.0)
                            },
                        )
                    }
                    "timing" -> add(JsonPrimitive(12.34))
                    "canvas_text" -> {
                        val text = task.jsonObject["text"]?.jsonPrimitive?.content.orEmpty()
                        add(JsonPrimitive(sha256Hex("fake-dataurl-$text")))
                    }
                    "webgl_renderer" -> add(JsonPrimitive("WebKit WebGL"))
                    "audio_fingerprint" -> add(JsonPrimitive(123.45))
                    else -> add(kotlinx.serialization.json.JsonNull)
                }
            }
        }
        fingerprint = sha256Hex(
            sha256Hex("fake-dataurl-StreamFi-fp-v1") + "|WebKit WebGL|123.45",
        )
        val attestBody = buildJsonObject {
            put("session_id", sessionId)
            put("nonce", nonce)
            put("responses", responses)
            put("fingerprint", fingerprint)
        }.toString()
        val attestText = post("${PrimeloadExtractor.SITE_ORIGIN}/api/v1/stream/attest", attestBody)
        ticket = json.parseToJsonElement(attestText).jsonObject["ticket"]?.jsonPrimitive?.content.orEmpty()
            .takeIf(String::isNotBlank) ?: throw Exception("Primeload: ticket ausente")

        val playerText = get("${PrimeloadExtractor.SITE_ORIGIN}/api/v1/player/$code")
        val player = json.parseToJsonElement(playerText).jsonObject
        sources = player["sources"]?.jsonArray.orEmpty()
        val master = player["master_manifest"]?.jsonPrimitive?.content.orEmpty()
        val masterUrl = master.toHttpUrl()
        cdnOrigin = "${masterUrl.scheme}://${masterUrl.host}"
        masterPath = masterUrl.encodedPath
    }

    fun masterPlaylist(): String {
        val body = authorizedGet(masterPath, "manifest")
        return rewriteMaster(body, masterPath)
    }

    fun variantPlaylist(path: String): String {
        val body = authorizedGet(path, "manifest")
        return rewriteVariant(body, path)
    }

    fun segment(path: String): Pair<ByteArray, String> = authorizedGetBytes(path, "segment")

    private fun rewriteMaster(playlist: String, path: String): String {
        val base = path.substringBeforeLast('/') + "/"
        return playlist.lines().joinToString("\n") { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                line
            } else {
                proxyManifestUrl(resolve(base, trimmed))
            }
        }
    }

    private fun rewriteVariant(playlist: String, path: String): String {
        val base = path.substringBeforeLast('/') + "/"
        return playlist.lines().joinToString("\n") { line ->
            val mapMatch = Regex("""#EXT-X-MAP:URI="([^"]+)"""").find(line)
            when {
                mapMatch != null -> {
                    val uri = mapMatch.groupValues[1]
                    line.replace(uri, proxySegmentUrl(resolve(base, uri)))
                }
                line.trim().isEmpty() || line.trim().startsWith("#") -> line
                else -> proxySegmentUrl(resolve(base, line.trim()))
            }
        }
    }

    private fun resolve(base: String, reference: String): String = when {
        reference.startsWith("/") -> reference
        reference.startsWith("http") -> reference.toHttpUrl().encodedPath
        else -> base + reference
    }

    private fun proxyManifestUrl(path: String): String =
        "/$sessionId/manifest?path=${URLEncoder.encode(path, "UTF-8")}"

    private fun proxySegmentUrl(path: String): String =
        "/$sessionId/segment?path=${URLEncoder.encode(path, "UTF-8")}"

    private fun authorizedGet(path: String, requestType: String): String =
        String(authorizedGetBytes(path, requestType).first, Charsets.UTF_8)

    private fun authorizedGetBytes(path: String, requestType: String): Pair<ByteArray, String> {
        val token = requestToken(path, requestType)
        val url = buildString {
            append(cdnOrigin).append(path)
            append("?token=").append(token)
            append("&requestType=").append(requestType)
            append("&sessionId=").append(sessionId)
            append("&fingerprint=").append(fingerprint)
        }
        val request = Request.Builder()
            .url(url)
            .headers(
                Headers.headersOf(
                    "User-Agent",
                    USER_AGENT,
                    "Origin",
                    PrimeloadExtractor.SITE_ORIGIN,
                    "Referer",
                    "$apiReferer",
                ),
            )
            .build()
        return client.newCall(request).execute().use { response: Response ->
            if (!response.isSuccessful) throw Exception("Primeload HTTP ${response.code} para $requestType")
            val body = response.body
            val bytes = body?.bytes() ?: ByteArray(0)
            val contentType = body?.contentType()?.toString()
                ?: if (requestType == "manifest") "application/vnd.apple.mpegurl" else "application/octet-stream"
            bytes to contentType
        }
    }

    private val apiReferer: String
        get() = "${PrimeloadExtractor.SITE_ORIGIN}/player/$code"

    private fun requestToken(path: String, requestType: String): String {
        ensureSocket()
        if (!connected.await(10, TimeUnit.SECONDS)) throw Exception("Primeload: socket no conectado")
        val id = ack.incrementAndGet()
        val queue = LinkedBlockingQueue<String>()
        tokenQueues[id] = queue
        val payload = buildJsonObject {
            put("requestType", requestType)
            when (requestType) {
                "segment" -> {
                    var variant = path.substringAfterLast('/').substringBefore('_')
                    var segIdx = -1
                    var track = 0
                    val namedInit = Regex("""_(\d+)_init-(\d+)\.mp4$""").find(path)
                    val namedSegment = Regex("""_(\d+)_(\d{4})-(\d+)\.m4s$""").find(path)
                    val variantSegment =
                        Regex("""\/(\d+p(?:-[a-z0-9]+)?)\/\d+p(?:-[a-z0-9]+)?_(\d{4})\.m4s$""").find(path)
                    val variantInit =
                        Regex("""\/(\d+p(?:-[a-z0-9]+)?)\/\d+p(?:-[a-z0-9]+)?_init\.mp4$""").find(path)
                    when {
                        variantSegment != null -> {
                            variant = variantSegment.groupValues[1]
                            segIdx = variantSegment.groupValues[2].toIntOrNull() ?: 0
                        }
                        variantInit != null -> variant = variantInit.groupValues[1]
                        namedSegment != null -> {
                            variant = namedSegment.groupValues[1]
                            segIdx = namedSegment.groupValues[2].toIntOrNull() ?: 0
                            track = namedSegment.groupValues[3].toIntOrNull() ?: 0
                        }
                        namedInit != null -> {
                            variant = namedInit.groupValues[1]
                            track = namedInit.groupValues[2].toIntOrNull() ?: 0
                        }
                    }
                    put("variant", variant)
                    put("segIdx", segIdx)
                    put("track", track)
                }
            }
            put("segmentUrl", path)
        }.toString()
        val frame = "42/video,$id[\"getToken\",$payload]"
        socket?.send(frame) ?: throw Exception("Primeload: socket cerrado")
        val response = queue.poll(15, TimeUnit.SECONDS)
            ?: throw Exception("Primeload: sin respuesta de token")
        tokenQueues.remove(id)
        val match = Regex(""""token":"([^"]+)"""").find(response)
            ?: throw Exception("Primeload: token no encontrado")
        return match.groupValues[1]
    }

    @Synchronized
    private fun ensureSocket() {
        if (socket != null) return
        connected = CountDownLatch(1)
        val url = "${PrimeloadExtractor.SITE_ORIGIN}/api/socket/?EIO=4&transport=websocket&ticket=$ticket"
            .replace("https://", "wss://")
        val request = Request.Builder()
            .url(url)
            .header("Origin", PrimeloadExtractor.SITE_ORIGIN)
            .header("User-Agent", USER_AGENT)
            .build()
        socket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    when {
                        text.startsWith("0{") -> webSocket.send("40/video")
                        text == "2" -> webSocket.send("3")
                        text.startsWith("40/video") -> Unit
                        text.startsWith("42/video,[\"connected\"") -> connected.countDown()
                        text.startsWith("43/video,") -> {
                            val id = text.substringAfter("43/video,").substringBefore("[").toIntOrNull()
                            if (id != null) tokenQueues[id]?.offer(text)
                        }
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    socket = null
                    connected.countDown()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    socket = null
                    connected.countDown()
                }
            },
        )
    }

    private fun get(url: String): String {
        val request = Request.Builder().url(url).headers(withCookies(apiHeaders)).build()
        return client.newCall(request).execute().use { response ->
            storeCookies(response)
            response.body?.string().orEmpty()
        }
    }

    private fun post(url: String, body: String): String {
        val request = Request.Builder()
            .url(url)
            .headers(withCookies(apiHeaders))
            .post(body.toRequestBody(JSON_MEDIA))
            .build()
        return client.newCall(request).execute().use { response ->
            storeCookies(response)
            response.body?.string().orEmpty()
        }
    }

    private fun withCookies(base: Headers): Headers {
        if (cookies.isEmpty()) return base
        return base.newBuilder()
            .add("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            .build()
    }

    private fun storeCookies(response: Response) {
        response.headers("Set-Cookie").forEach { header ->
            val pair = header.substringBefore(";")
            val name = pair.substringBefore("=").trim()
            val value = pair.substringAfter("=", "").trim()
            if (name.isNotBlank()) cookies[name] = value
        }
    }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
        private val JSON_MEDIA = "application/json".toMediaType()

        private fun sha256Hex(value: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}

private object PrimeloadProxy {
    private val SESSIONS = ConcurrentHashMap<String, PrimeloadSession>()
    private var server: ServerSocket? = null
    private var port = 0

    @Synchronized
    private fun ensureServer() {
        if (server != null) return
        server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("127.0.0.1", 0))
        }
        port = (server as ServerSocket).localPort
        Thread {
            while (true) {
                val socket = try {
                    (server as? ServerSocket)?.accept() ?: break
                } catch (e: Exception) {
                    break
                }
                Thread { handle(socket) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    fun register(session: PrimeloadSession): String {
        ensureServer()
        val id = UUID.randomUUID().toString()
        SESSIONS[id] = session
        return id
    }

    fun baseUrl(): String {
        ensureServer()
        return "http://127.0.0.1:$port"
    }

    private fun handle(socket: java.net.Socket) {
        try {
            val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val output = socket.getOutputStream().bufferedWriter(Charsets.ISO_8859_1)
            val requestLine = input.readLine() ?: return
            val path = requestLine.split(" ").getOrNull(1).orEmpty()
            while (input.readLine()?.isNotEmpty() == true) Unit

            val parts = path.split("?", limit = 2)
            val segments = parts[0].trim('/').split('/')
            val session = SESSIONS[segments.getOrNull(0)]
            if (session == null || segments.size < 2) {
                write(output, 404, "text/plain", "Not found".toByteArray())
                return
            }
            val query = parts.getOrNull(1).orEmpty()
                .split("&")
                .associate { param ->
                    val pair = param.split("=", limit = 2)
                    URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair.getOrNull(1).orEmpty(), "UTF-8")
                }
            try {
                when (segments[1]) {
                    "master.m3u8" -> writeText(output, session.masterPlaylist())
                    "manifest" -> writeText(output, session.variantPlaylist(query["path"].orEmpty()))
                    "segment" -> {
                        val (bytes, contentType) = session.segment(query["path"].orEmpty())
                        write(output, 200, contentType, bytes)
                    }
                    else -> write(output, 404, "text/plain", "Not found".toByteArray())
                }
            } catch (e: Exception) {
                write(output, 500, "text/plain", e.message.orEmpty().toByteArray())
            }
        } catch (e: Exception) {
            // El reproductor canceló la petición; no hay nada que informar.
        } finally {
            try { socket.close() } catch (e: Exception) {}
        }
    }

    private fun writeText(output: java.io.Writer, text: String) =
        write(output, 200, "application/vnd.apple.mpegurl", text.toByteArray(Charsets.UTF_8))

    private fun write(output: java.io.Writer, status: Int, contentType: String, body: ByteArray) {
        output.write("HTTP/1.1 $status ${if (status == 200) "OK" else "Error"}\r\n")
        output.write("Content-Type: $contentType\r\n")
        output.write("Content-Length: ${body.size}\r\n")
        output.write("Access-Control-Allow-Origin: *\r\n")
        output.write("Cache-Control: no-store\r\n")
        output.write("Connection: close\r\n\r\n")
        output.flush()
        output.write(String(body, Charsets.ISO_8859_1))
        output.flush()
    }
}
