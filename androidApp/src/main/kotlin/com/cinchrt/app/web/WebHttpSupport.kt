package com.cinchrt.app.web

import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

internal const val DEFAULT_WEB_MAX_RAW_BYTES = 512 * 1024

/**
 * Reads up to [maxBytes] bytes from [body] without loading unbounded payloads into memory.
 */
internal fun readBoundedBodyText(
    body: ResponseBody,
    maxBytes: Int = DEFAULT_WEB_MAX_RAW_BYTES,
    charset: Charset = Charsets.UTF_8,
): String {
    require(maxBytes >= 0) { "maxBytes must be non-negative (got $maxBytes)" }
    if (maxBytes == 0) return ""
    val buffer = ByteArray(8192)
    val output = ByteArrayOutputStream(minOf(maxBytes, 16384))
    body.byteStream().use { input ->
        var remaining = maxBytes
        while (remaining > 0) {
            val bytesToRead = minOf(buffer.size, remaining)
            val count = input.read(buffer, 0, bytesToRead)
            if (count == -1) break
            output.write(buffer, 0, count)
            remaining -= count
        }
    }
    return String(output.toByteArray(), charset)
}
