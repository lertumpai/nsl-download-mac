package com.nsl.downloader.bilibili

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.MessageDigest

/** Resolves the visitor's available AVC/AAC renditions; signed URLs are never queued. */
class BilibiliResolver(private val client: OkHttpClient) {
    data class Source(val height: Int, val videoUrl: String, val audioUrl: String?) {
        val label: String get() = if (height > 0) "${height}p" else "Original"
    }
    data class Resolved(val title: String, val sources: List<Source>)

    companion object {
        const val DESKTOP_AGENT = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
        private val domains = listOf("bilibili.com", "bilibili.tv", "biliintl.com", "b23.tv")
        fun isBilibiliUrl(url: String): Boolean = url.toHttpUrlOrNull()?.host?.let { host ->
            domains.any { host == it || host.endsWith(".$it") }
        } == true

        fun isVideoPage(url: String): Boolean {
            if (!isBilibiliUrl(url)) return false
            val u = url.toHttpUrlOrNull() ?: return false
            return if (u.host == "bilibili.com" || u.host.endsWith(".bilibili.com")) {
                Regex("^/video/(BV[0-9A-Za-z]+|av[0-9]+)(?:/|$)").containsMatchIn(u.encodedPath)
            } else Regex("^/(?:[a-zA-Z]{2}/)?(?:video/[0-9]+|play/[0-9]+/[0-9]+)(?:/|$)")
                .containsMatchIn(u.encodedPath)
        }

        /** Both sites use different envelopes for their split-track responses. */
        internal fun parse(root: JsonObject): List<Source> {
            val data = root.obj("data") ?: root.obj("result") ?: root
            val play = data.obj("playurl") ?: data
            val dash = play.obj("dash")
            val audio = (dash?.array("audio") ?: play.array("audio_resource"))
                ?.mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }
                ?.filter { it.str("codecs").isBlank() || it.str("codecs").startsWith("mp4a") }
                ?.sortedByDescending { it.num("bandwidth") }
                ?.firstNotNullOfOrNull { mediaUrl(it) }
            val videos = dash?.array("video") ?: play.array("video")
            val sources = videos?.mapNotNull { entry ->
                if (!entry.isJsonObject) return@mapNotNull null
                val item = entry.asJsonObject
                val v = item.obj("video_resource") ?: item
                val codec = v.str("codecs")
                if (v.num("codecid") !in listOf(0, 7) || v.num("codec_id") !in listOf(0, 7) ||
                    (codec.isNotBlank() && !codec.startsWith("avc"))) return@mapNotNull null
                val url = mediaUrl(v) ?: return@mapNotNull null
                // DASH video is silent without its matching audio rendition.
                if (audio == null) return@mapNotNull null
                Source(v.num("height"), url, audio)
            }.orEmpty()
            if (sources.isNotEmpty()) return sources.sortedByDescending { it.height }.distinctBy { it.height }
            // A single progressive MP4 already contains audio. Multiple durl entries
            // are segments of one video, never independent download choices.
            val durl = play.array("durl")
            if (durl?.size() == 1) {
                val item = durl[0].asJsonObject
                val url = mediaUrl(item)
                if (url != null && url.toHttpUrl().encodedPath.endsWith(".mp4", true)) {
                    return listOf(Source(0, url, null))
                }
            }
            return emptyList()
        }

        private fun mediaUrl(o: JsonObject): String? = sequenceOf("baseUrl", "base_url", "url")
            .map { o.str(it) }.firstOrNull { it.toHttpUrlOrNull() != null }
        private fun JsonObject.obj(key: String) = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
        private fun JsonObject.array(key: String): JsonArray? = get(key)?.takeIf { it.isJsonArray }?.asJsonArray
        private fun JsonObject.str(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        private fun JsonObject.num(key: String) = str(key).toIntOrNull() ?: 0
    }

    fun resolve(pageUrl: String, cookieFor: (String) -> String? = { null }): Resolved {
        require(isVideoPage(pageUrl)) { "Open a Bilibili video first" }
        val page = pageUrl.toHttpUrl()
        fun api(url: String, allowError: Boolean = false): JsonObject {
            val req = Request.Builder().url(url).header("User-Agent", DESKTOP_AGENT)
                .header("Referer", pageUrl)
            cookieFor(url)?.takeIf { it.isNotBlank() }?.let { req.header("Cookie", it) }
            return client.newCall(req.build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Bilibili HTTP ${response.code}. Open the site and try again.")
                val body = response.body ?: throw IOException("Empty Bilibili response")
                val source = body.source()
                source.request(4_000_001)
                if (source.buffer.size > 4_000_000) throw IOException("Bilibili response too large")
                val root = JsonParser.parseString(source.readUtf8()).asJsonObject
                if (!allowError && root.num("code") != 0) throw IOException(
                    "Bilibili: ${root.str("message").ifBlank { "Video unavailable" }}. Check access or sign in on the page."
                )
                root
            }
        }
        val china = page.host == "bilibili.com" || page.host.endsWith(".bilibili.com")
        if (!china) {
            val parts = page.pathSegments.filter { it.isNotBlank() }
            val episode = parts.contains("play")
            val id = parts.last()
            val url = "https://api.bilibili.tv/intl/gateway/web/playurl".toHttpUrl().newBuilder()
                .addQueryParameter("platform", "web").addQueryParameter(if (episode) "ep_id" else "aid", id).build()
            return Resolved("", parse(api(url.toString())))
        }
        val id = page.pathSegments[1]
        val idKey = if (id.startsWith("BV")) "bvid" else "aid"
        val idValue = if (idKey == "aid") id.removePrefix("av") else id
        val viewUrl = "https://api.bilibili.com/x/web-interface/view".toHttpUrl().newBuilder()
            .addQueryParameter(idKey, idValue).build()
        val info = api(viewUrl.toString()).obj("data") ?: throw IOException("Bilibili video not found")
        val part = (page.queryParameter("p")?.toIntOrNull() ?: 1).coerceAtLeast(1)
        val pages = info.array("pages") ?: throw IOException("Bilibili parts unavailable")
        if (part > pages.size()) throw IOException("Bilibili part unavailable")
        val selected = pages[part - 1].asJsonObject
        val nav = api("https://api.bilibili.com/x/web-interface/nav", allowError = true)
            .obj("data")?.obj("wbi_img") ?: throw IOException("Bilibili session unavailable")
        val lookup = listOf("img_url", "sub_url").joinToString("") { nav.str(it).substringAfterLast('/').substringBefore('.') }
        val table = intArrayOf(46,47,18,2,53,8,23,32,15,50,10,31,58,3,45,35,27,43,5,49,33,9,42,19,29,28,14,39,12,38,41,13)
        if (lookup.length < 59) throw IOException("Invalid Bilibili session")
        val key = table.map { lookup[it] }.joinToString("")
        val params = sortedMapOf(idKey to idValue, "cid" to selected.str("cid"), "qn" to "127",
            "fnval" to "16", "fnver" to "0", "fourk" to "1", "wts" to (System.currentTimeMillis() / 1000).toString())
        val query = "https://api.bilibili.com/x/player/wbi/playurl".toHttpUrl().newBuilder()
        params.forEach { (k, v) -> query.addQueryParameter(k, v) }
        val sign = MessageDigest.getInstance("MD5").digest((query.build().encodedQuery + key).toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        query.addQueryParameter("w_rid", sign)
        val title = info.str("title") + if (pages.size() > 1) " - ${selected.str("part")}" else ""
        return Resolved(title, parse(api(query.build().toString())))
    }
}
