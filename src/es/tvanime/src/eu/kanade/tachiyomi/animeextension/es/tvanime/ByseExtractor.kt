package eu.kanade.tachiyomi.animeextension.es.tvanime

import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.POST
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class ByseExtractor(
    private val client: OkHttpClient,
    private val json: Json,
    private val embedOrigin: String,
) {

    private val cookies = LinkedHashMap<String, String>()

    fun videosFromUrl(embedUrl: String, prefix: String): List<Video> {
        val embedHttpUrl = embedUrl.toHttpUrl()
        val baseUrl = "${embedHttpUrl.scheme}://${embedHttpUrl.host}"
        val code = embedHttpUrl.pathSegments.last { it.isNotBlank() }
        val ua = USER_AGENT

        val apiHeaders = Headers.headersOf(
            "User-Agent",
            ua,
            "Accept",
            "application/json, text/plain, */*",
            "Origin",
            baseUrl,
            "Referer",
            embedUrl,
        )
        val embedHeaders = apiHeaders.newBuilder().apply {
            add("Content-Type", "application/json")
            add("X-Embed-Origin", embedOrigin)
            add("X-Embed-Referer", "$embedOrigin/")
            add("X-Embed-Parent", embedUrl)
        }.build()

        val challengeText = post(
            "$baseUrl/api/videos/access/challenge",
            "{}",
            apiHeaders,
        )
        val challenge = json.parseToJsonElement(challengeText).jsonObject
        val challengeId = challenge["challenge_id"]?.jsonPrimitive?.content
            ?: throw Exception("Byse: challenge_id ausente")
        val nonce = challenge["nonce"]?.jsonPrimitive?.content
            ?: throw Exception("Byse: nonce ausente")

        val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val publicKey = keyPair.public as ECPublicKey
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(keyPair.private)
            update(nonce.toByteArray(Charsets.UTF_8))
        }.sign()

        val jwk = buildJsonObject {
            put("kty", "EC")
            put("crv", "P-256")
            put("x", b64Url(publicKey.w.affineX.toFixedBytes(32)))
            put("y", b64Url(publicKey.w.affineY.toFixedBytes(32)))
        }
        val clientInfo = buildJsonObject {
            put("user_agent", ua)
            putJsonObjectArray("brand_full_versions") {
                add(
                    buildJsonObject {
                        put("brand", "Chromium")
                        put("version", "122.0.0.0")
                    },
                )
            }
            put("platform", "Windows")
            put("hardware_concurrency", 8)
            put("device_memory", 8)
            put("pointer_type", "fine,hover")
        }
        val storage = buildJsonObject {
            put("cookie", "")
            put("local_storage", "")
            put("indexed_db", "")
            put("cache_storage", "")
        }
        val attestBody = buildJsonObject {
            put("viewer_id", "")
            put("device_id", "")
            put("challenge_id", challengeId)
            put("nonce", nonce)
            put("signature", b64Url(signatureToRaw(signature)))
            put("public_key", jwk)
            put("client", clientInfo)
            put("storage", storage)
            put("attributes", buildJsonObject { put("entropy", "medium") })
        }.toString()

        val attestText = post("$baseUrl/api/videos/access/attest", attestBody, embedHeaders)
        val attestation = json.parseToJsonElement(attestText).jsonObject
        val fingerprint = buildJsonObject {
            put("token", attestation["token"]?.jsonPrimitive?.content.orEmpty())
            put("viewer_id", attestation["viewer_id"]?.jsonPrimitive?.content.orEmpty())
            put("device_id", attestation["device_id"]?.jsonPrimitive?.content.orEmpty())
            attestation["confidence"]?.let { put("confidence", it) }
        } // JsonObject: el servidor exige un objeto, no un string ("invalid request body" -> 400)

        val captchaText = post("$baseUrl/api/videos/$code/embed/captcha", "{}", embedHeaders)
        val captcha = json.parseToJsonElement(captchaText).jsonObject
        val powNonce = captcha["pow_nonce"]?.jsonPrimitive?.content
            ?: throw Exception("Byse: pow_nonce ausente")
        val difficulty = captcha["pow_difficulty"]?.jsonPrimitive?.content?.toIntOrNull() ?: 16
        val solution = powSolve(powNonce, difficulty)
        val verifyBody = buildJsonObject {
            put("pow_token", captcha["pow_token"]?.jsonPrimitive?.content.orEmpty())
            put("solution", solution)
        }.toString()
        val verifyText = post("$baseUrl/api/videos/$code/embed/captcha/verify", verifyBody, embedHeaders)
        val captchaToken = json.parseToJsonElement(verifyText).jsonObject["token"]?.jsonPrimitive?.content
            ?: throw Exception("Byse: token de captcha ausente")

        val playbackHeaders = embedHeaders.newBuilder().add("X-Captcha-Token", captchaToken).build()
        val playbackBody = buildJsonObject { put("fingerprint", fingerprint) }.toString()
        val playbackText = post("$baseUrl/api/videos/$code/embed/playback", playbackBody, playbackHeaders)
        val playback = json.parseToJsonElement(playbackText).jsonObject["playback"]?.jsonObject
            ?: throw Exception("Byse: playback ausente -> ${playbackText.take(90)}")

        val version = playback["version"]?.jsonPrimitive?.content?.toIntOrNull()
            ?: throw Exception("Byse: version ausente")
        val parts = playback["key_parts"]?.jsonArray ?: throw Exception("Byse: key_parts ausente")
        val keyPart1 = parts.getOrNull(version - 1)?.jsonPrimitive?.content
            ?: throw Exception("Byse: key parte 1 ausente")
        val keyPart2 = parts.getOrNull((31 - version) - 1)?.jsonPrimitive?.content
            ?: throw Exception("Byse: key parte 2 ausente")
        val key = b64UrlDecode(keyPart1) + b64UrlDecode(keyPart2)
        val iv = b64UrlDecode(playback["iv"]?.jsonPrimitive?.content.orEmpty())
        val payload = b64UrlDecode(playback["payload"]?.jsonPrimitive?.content.orEmpty())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val decrypted = String(cipher.doFinal(payload), Charsets.UTF_8)
        val sources = json.parseToJsonElement(decrypted).jsonObject["sources"]?.jsonArray
            ?: return emptyList()

        return sources.mapIndexedNotNull { index, source ->
            val sourceObj = source.jsonObject
            val url = sourceObj["url"]?.jsonPrimitive?.content ?: return@mapIndexedNotNull null
            val quality = sourceObj["label"]?.jsonPrimitive?.content
                ?: sourceObj["quality"]?.jsonPrimitive?.content
                ?: "${index + 1}"
            Video(
                videoUrl = url,
                videoTitle = "$prefix Byse $quality",
                // embedOrigin es solo el host ("tvanime.tv"), sin esquema: un Origin/Referer así
                // es inválido y el CDN responde 403. Se usan los del propio embed de Byse.
                headers = Headers.headersOf(
                    "User-Agent",
                    ua,
                    "Origin",
                    baseUrl,
                    "Referer",
                    embedUrl,
                ),
            )
        }
    }

    private fun post(url: String, body: String, headers: Headers): String {
        val requestHeaders = if (cookies.isEmpty()) {
            headers
        } else {
            headers.newBuilder().add("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }).build()
        }
        return client.newCall(POST(url, body = body.toRequestBody(JSON_MEDIA), headers = requestHeaders))
            .execute().use { response ->
                response.headers("Set-Cookie").forEach { header ->
                    val pair = header.substringBefore(";")
                    val name = pair.substringBefore("=").trim()
                    val value = pair.substringAfter("=", "").trim()
                    if (name.isNotBlank()) cookies[name] = value
                }
                response.body.string()
            }
    }

    private fun powSolve(nonce: String, difficulty: Int): String {
        val prefix = "$nonce:"
        var counter = 0
        while (true) {
            if (leadingZeros(powHash("$prefix$counter".toByteArray(Charsets.ISO_8859_1))) >= difficulty) {
                return counter.toString()
            }
            counter++
        }
    }

    private fun powHash(input: ByteArray): IntArray {
        val s = intArrayOf(1779033703, 3144134277L.toInt(), 1013904242L.toInt(), 2773480762L.toInt())
        for (byte in input) {
            s[0] = Integer.rotateLeft(s[0] + (byte.toInt() and 0xff), 7)
            mix(s)
        }
        repeat(8) { mix(s) }
        val r = IntArray(512)
        for (i in r.indices) {
            mix(s)
            r[i] = s[0] xor s[2]
        }
        repeat(2) {
            for (i in r.indices) {
                val a = r[i] and 511
                var c = r[i] + r[a]
                c = Integer.rotateLeft(c, 13)
                c = c xor (r[(i + 1) and 511] * 2654435761L.toInt())
                r[i] = c
                s[0] = s[0] xor c
                mix(s)
            }
        }
        val result = IntArray(8)
        for (i in result.indices) {
            mix(s)
            var acc = s[0]
            val base = i * 64
            for (j in 0 until 64) {
                val value = r[base + j]
                acc = Integer.rotateLeft(acc + value, 5)
                acc = acc xor (value * 2246822519L.toInt())
            }
            result[i] = acc xor s[2]
        }
        return result
    }

    private fun mix(s: IntArray) {
        s[0] = s[0] + s[1]
        s[3] = Integer.rotateLeft(s[3] xor s[0], 16)
        s[2] = s[2] + s[3]
        s[1] = Integer.rotateLeft(s[1] xor s[2], 12)
        s[0] = s[0] + s[1]
        s[3] = Integer.rotateLeft(s[3] xor s[0], 8)
        s[2] = s[2] + s[3]
        s[1] = Integer.rotateLeft(s[1] xor s[2], 7)
    }

    private fun leadingZeros(hash: IntArray): Int {
        for (word in hash) {
            if (word != 0) return Integer.numberOfLeadingZeros(word)
        }
        return 256
    }

    private fun b64UrlDecode(value: String): ByteArray = Base64.getUrlDecoder().decode(value)

    private fun b64Url(value: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(value)

    private fun signatureToRaw(der: ByteArray): ByteArray {
        var pos = 1
        pos += if ((der[pos].toInt() and 0x80) != 0) {
            1 + (der[pos].toInt() and 0x7f)
        } else {
            1
        }
        pos++ // INTEGER tag
        val rLength = der[pos++].toInt() and 0xff
        val r = der.copyOfRange(pos, pos + rLength)
        pos += rLength
        pos++ // INTEGER tag
        val sLength = der[pos++].toInt() and 0xff
        val s = der.copyOfRange(pos, pos + sLength)
        return ByteArray(64).apply {
            copyFixed(r, this, 0)
            copyFixed(s, this, 32)
        }
    }

    private fun copyFixed(source: ByteArray, target: ByteArray, targetOffset: Int) {
        var start = 0
        while (start < source.size - 1 && source[start] == 0.toByte()) start++
        val length = minOf(source.size - start, 32)
        System.arraycopy(source, start, target, targetOffset + (32 - length), length)
    }

    private fun java.math.BigInteger.toFixedBytes(size: Int): ByteArray {
        val bytes = toByteArray()
        return ByteArray(size).apply {
            val length = minOf(bytes.size, size)
            System.arraycopy(bytes, bytes.size - length, this, size - length, length)
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putJsonObjectArray(
        name: String,
        block: kotlinx.serialization.json.JsonArrayBuilder.() -> Unit,
    ) {
        put(name, kotlinx.serialization.json.buildJsonArray(block))
    }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
        private val JSON_MEDIA = "application/json".toMediaType()
    }
}
