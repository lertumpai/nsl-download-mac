package com.nsl.downloader.service

import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response

/** Each download has its own session, including redirects and concurrent segment requests. */
internal class HlsSession(
    private val entry: HttpUrl,
    private val browserCookies: (String) -> String?
) : Interceptor {
    private val cookies = mutableListOf<Cookie>()
    private val replacedEntryCookies = mutableSetOf<String>()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        val sameOrigin = url.scheme == entry.scheme && url.host == entry.host && url.port == entry.port
        val builder = request.newBuilder()
        if (!sameOrigin) builder.removeHeader("Authorization").removeHeader("Cookie")
        val captured = request.header("Cookie").orEmpty()
        // A captured Cookie header carries no Path attributes. For a different path,
        // keep only captured cookies the browser also considers valid for this URL.
        val initial = when {
            !sameOrigin || captured.isBlank() -> emptyList()
            entry.encodedPath == url.encodedPath -> cookiePairs(captured)
            else -> cookiePairs(captured).intersect(cookiePairs(browserCookies(url.toString()).orEmpty()).toSet()).toList()
        }
        synchronized(cookies) {
            val now = System.currentTimeMillis()
            cookies.removeAll { it.expiresAt <= now }
            val scoped = cookies.filter { it.matches(url) }.sortedByDescending { it.path.length }
            val retained = initial.filter { it.substringBefore('=') !in replacedEntryCookies }
            val value = (scoped.map { "${it.name}=${it.value}" } + retained).joinToString("; ")
            if (value.isEmpty()) builder.removeHeader("Cookie") else builder.header("Cookie", value)
        }
        val response = chain.proceed(builder.build())
        val issued = Cookie.parseAll(url, response.headers)
        if (issued.isNotEmpty()) synchronized(cookies) {
            for (cookie in issued) {
                if (sameOrigin || cookie.matches(entry)) replacedEntryCookies.add(cookie.name)
                cookies.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
                if (cookie.expiresAt > System.currentTimeMillis()) cookies.add(cookie)
            }
        }
        return response
    }

    private fun cookiePairs(value: String) = value.split(';').map { it.trim() }.filter { '=' in it }
}
