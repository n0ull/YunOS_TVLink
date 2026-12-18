package app.tvlink.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** YunOS request encoding and settlement shared by each platform's persistent cast connection. */
internal interface CastController {
    enum class Reply { ACCEPTED, REJECTED, UNCERTAIN, NOT_SENT }

    data class PlaybackInfo(
        val name: String = "",
        val duration: Long = 0,
        val position: Long = 0,
        val volume: Int = -1,
        val rate: Int = 0,
        val state: String = "",
    )

    var onEvent: ((state: String, duration: Long, position: Long, volume: Int, rate: Int) -> Unit)?
    var onDisconnected: () -> Unit
    var permitsWrite: () -> Boolean

    val sessionId: String
    val isConnected: Boolean

    fun connect(timeoutMs: Int = 10_000): Boolean

    fun disconnect()

    /** Serialize one exchange. Recheck both write guards immediately before writing the first byte. */
    fun exchange(
        headBytes: ByteArray,
        bodyBytes: ByteArray,
        canStart: () -> Boolean,
        onWriteStarted: () -> Unit,
    ): Pair<String, String>?

    fun setMedia(
        type: String,
        url: String,
        title: String,
        thumbnail: String?,
        canStart: () -> Boolean,
    ): Reply {
        val body =
            buildString {
                append("""{"content_url":${JsonPrimitive(url)},"content_name":${JsonPrimitive(title)},""")
                if (thumbnail != null) append(""""thumbnail_url":${JsonPrimitive(thumbnail)},""")
                append(""""exclusive":true,"start_position":0}""")
            }
        return postRequest("/setmedia", body, mapOf("yunos-mediatype" to type), canStart)
    }

    fun play(canStart: () -> Boolean = { true }): Reply = postRequest("/play", canStart = canStart)

    fun pause(canStart: () -> Boolean = { true }): Reply = postRequest("/pause", canStart = canStart)

    fun stop(): Reply = postRequest("/stop")

    fun seek(
        millis: Long,
        canStart: () -> Boolean = { true },
    ): Reply = postRequest("/seek?value=$millis", canStart = canStart)

    fun setVolume(
        value: Int,
        canStart: () -> Boolean = { true },
    ): Reply = postRequest("/volume?value=$value", canStart = canStart)

    fun setRate(value: Int): Reply = postRequest("/rate?value=$value")

    fun playbackInfo(): PlaybackInfo? {
        val (code, body) = requestRaw("GET", "/playback-info", null) ?: return null
        if (!code.startsWith("200")) return null
        val fields = parseJson(body)
        return PlaybackInfo(
            name = fields.text("name"),
            duration = fields.long("duration"),
            position = fields.long("position"),
            volume = fields.text("volume").toIntOrNull() ?: -1,
            rate = fields.long("rate").toInt(),
            state = fields.text("state"),
        )
    }

    fun serverInfo(): CastServerInfo? {
        val (code, body) = requestRaw("GET", "/server-info", null) ?: return null
        if (!code.startsWith("200")) return null
        val fields = parseJson(body)
        return CastServerInfo(
            features = fields.text("features"),
            protocolVers = fields.text("protocol_vers"),
            serverVers = fields.text("server_vers"),
            serverCode = fields.text("server_code"),
            displayName = fields.text("display_name"),
        )
    }

    private fun postRequest(
        uri: String,
        body: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        canStart: () -> Boolean = { true },
    ): Reply {
        var writeStarted = false
        val response = requestRaw("POST", uri, body, extraHeaders, canStart) { writeStarted = true }
        if (!writeStarted) return Reply.NOT_SENT
        return when (val code = response?.first) {
            null, "" -> Reply.UNCERTAIN
            "200" -> Reply.ACCEPTED
            else -> if (code.toIntOrNull() in 100..599) Reply.REJECTED else Reply.UNCERTAIN
        }
    }

    private fun requestRaw(
        method: String,
        uri: String,
        body: String?,
        extraHeaders: Map<String, String> = emptyMap(),
        canStart: () -> Boolean = { true },
        onWriteStarted: () -> Unit = {},
    ): Pair<String, String>? {
        val bodyBytes = body?.encodeToByteArray() ?: ByteArray(0)
        val headBytes =
            buildString {
                append(method).append(' ').append(uri).append(" HTTP/1.1\r\n")
                append("yunos-device-id: tvlink\r\n")
                append("yunos-session-id: ").append(sessionId).append("\r\n")
                for ((k, v) in extraHeaders) append(k).append(": ").append(v).append("\r\n")
                append("Content-Length: ").append(bodyBytes.size).append("\r\n\r\n")
            }.encodeToByteArray()
        return exchange(headBytes, bodyBytes, canStart, onWriteStarted)
    }

    fun dispatchEvent(startLine: String) {
        val params =
            startLine
                .substringAfter('?', "")
                .substringBefore(' ')
                .split('&')
                .mapNotNull { part ->
                    val sep = part.indexOf('=')
                    if (sep > 0) part.substring(0, sep) to part.substring(sep + 1) else null
                }.toMap()
        onEvent?.invoke(
            params["state"].orEmpty(),
            params["duration"]?.toLongOrNull() ?: 0L,
            params["position"]?.toLongOrNull() ?: 0L,
            params["volume"]?.toIntOrNull() ?: -1,
            0,
        )
    }

    private fun parseJson(body: String): JsonObject =
        runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())

    private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.long(key: String): Long = (this[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L

    private companion object {
        val json = Json { isLenient = true }
    }
}
