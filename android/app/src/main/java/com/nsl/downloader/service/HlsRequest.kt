package com.nsl.downloader.service

import okhttp3.Request
import java.io.IOException

/** Safe to display in the Library. Messages contain no URLs, tokens, or cookies. */
internal class HlsFailure(message: String, val retryAfterBackoff: Boolean = false, val status: Int? = null) : IOException(message)

// WebView cache validators and ranges refer to the browser's cached resource.
// OkHttp has its own cache, compression and connection handling.
private val browserTransportHeaders = setOf(
    "accept-encoding", "range", "if-range", "if-none-match", "if-modified-since",
    "if-match", "if-unmodified-since", "host", "connection", "content-length",
    "transfer-encoding"
)

internal fun hlsRequest(url: String, headers: Map<String, String>): Request =
    Request.Builder().url(url).apply {
        headers.forEach { (name, value) ->
            if (value.isNotBlank() && name.lowercase() !in browserTransportHeaders) header(name, value)
        }
    }.build()
