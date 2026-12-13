package app.tvlink.app

import app.tvlink.protocol.IpLiterals

/** Request parsing and response selection shared by the platform media listeners. */
internal object MediaHttp {
    data class Request(
        val method: String,
        val path: String,
        val range: String?,
    ) {
        val isSupported: Boolean get() = method == "GET" || method == "HEAD"
    }

    data class Response(
        val headers: String,
        val from: Long = 0,
        val bytesToSend: Long = 0,
    )

    private sealed interface RangeOutcome {
        data object Full : RangeOutcome

        data class Span(
            val from: Long,
            val to: Long,
        ) : RangeOutcome

        data object Unsatisfiable : RangeOutcome
    }

    fun isAllowedSource(
        client: String,
        allowedClientIp: String?,
    ): Boolean =
        allowedClientIp == null || IpLiterals.canonicalLiteral(client) == IpLiterals.canonicalLiteral(allowedClientIp)

    fun parseRequest(readLine: () -> String?): Request? {
        val parts = (readLine() ?: return null).split(' ')
        if (parts.size < 2) return null
        val path = parts[1].substringBefore('?').removePrefix("/")
        var range: String? = null
        var totalChars = 0
        while (true) {
            val line = readLine() ?: return null
            totalChars += line.length + 2
            if (totalChars > MAX_HEADER_CHARS) return null
            if (line.isEmpty()) return Request(parts[0], path, range)
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().equals("Range", ignoreCase = true)) {
                range = line.substring(colon + 1).trim(' ', '\t')
            }
        }
    }

    fun response(
        request: Request,
        mime: String,
        total: Long,
    ): Response {
        val isHead = request.method == "HEAD"
        return when (val outcome = resolveRange(request.range, total)) {
            RangeOutcome.Unsatisfiable -> {
                Response(
                    "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Type: $mime\r\n" +
                        "Content-Range: bytes */$total\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                )
            }

            is RangeOutcome.Span -> {
                val length = outcome.to - outcome.from + 1
                Response(
                    "HTTP/1.1 206 Partial Content\r\nContent-Type: $mime\r\nAccept-Ranges: bytes\r\n" +
                        "Content-Range: bytes ${outcome.from}-${outcome.to}/$total\r\n" +
                        "Content-Length: $length\r\nConnection: close\r\n\r\n",
                    from = outcome.from,
                    bytesToSend = if (isHead) 0 else length,
                )
            }

            RangeOutcome.Full -> {
                Response(
                    "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nAccept-Ranges: bytes\r\n" +
                        "Content-Length: $total\r\nConnection: close\r\n\r\n",
                    bytesToSend = if (isHead) 0 else total,
                )
            }
        }
    }

    private fun resolveRange(
        rangeHeader: String?,
        total: Long,
    ): RangeOutcome {
        if (rangeHeader == null) return RangeOutcome.Full
        val match = RANGE_REGEX.matchEntire(rangeHeader.trim()) ?: return RangeOutcome.Unsatisfiable
        val startText = match.groupValues[1]
        val endText = match.groupValues[2]
        if ((startText.isEmpty() && endText.isEmpty()) || total <= 0) return RangeOutcome.Unsatisfiable
        if (startText.isEmpty()) {
            val suffix = endText.toLongOrNull()?.takeIf { it > 0 } ?: return RangeOutcome.Unsatisfiable
            return RangeOutcome.Span(maxOf(0, total - suffix), total - 1)
        }
        val from = startText.toLongOrNull()?.takeIf { it < total } ?: return RangeOutcome.Unsatisfiable
        val end = if (endText.isEmpty()) total - 1 else endText.toLongOrNull() ?: return RangeOutcome.Unsatisfiable
        return if (end < from) RangeOutcome.Unsatisfiable else RangeOutcome.Span(from, minOf(end, total - 1))
    }

    private const val MAX_HEADER_CHARS = 32 * 1024
    private val RANGE_REGEX = Regex("""bytes=(\d*)-(\d*)""")

    fun mimeOf(displayName: String): String =
        MIME_TYPES[displayName.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"

    private val MIME_TYPES =
        mapOf(
            "mp4" to "video/mp4",
            "mkv" to "video/x-matroska",
            "ts" to "video/mp2t",
            "webm" to "video/webm",
            "mov" to "video/quicktime",
            "m4v" to "video/x-m4v",
            "avi" to "video/x-msvideo",
            "mp3" to "audio/mpeg",
            "aac" to "audio/aac",
            "flac" to "audio/flac",
            "wav" to "audio/wav",
            "ogg" to "audio/ogg",
            "m4a" to "audio/mp4",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "png" to "image/png",
            "webp" to "image/webp",
            "gif" to "image/gif",
        )
}
