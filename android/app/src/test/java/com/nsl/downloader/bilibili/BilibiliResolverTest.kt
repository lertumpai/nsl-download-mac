package com.nsl.downloader.bilibili

import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class BilibiliResolverTest {
    private fun parse(json: String) = BilibiliResolver.parse(JsonParser.parseString(json).asJsonObject)

    @Test fun classifiesBothSitesAndRejectsLookalikes() {
        listOf("https://www.bilibili.tv/th/video/2046428980", "https://www.bilibili.tv/en/play/123/456",
            "https://www.bilibili.com/video/BV1xx411c7mD?p=2", "https://m.bilibili.com/video/av123").forEach {
            assertTrue(it, BilibiliResolver.isVideoPage(it))
        }
        listOf("https://www.bilibili.tv/", "https://bilibili.tv.evil.test/en/video/1",
            "https://www.bilibili.com/video/").forEach { assertFalse(it, BilibiliResolver.isVideoPage(it)) }
        assertTrue(BilibiliResolver.isBilibiliUrl("https://b23.tv/aBc"))
    }

    @Test fun internationalPairsAvcWithAacAndIgnoresLockedQualities() {
        val sources = parse("""{"data":{"playurl":{"video":[
          {"video_resource":{"height":1080,"codec_id":7}},
          {"video_resource":{"height":720,"codec_id":7,"codecs":"avc1.64001F","url":"https://cdn.test/video.m4s"}},
          {"video_resource":{"height":1080,"codec_id":12,"codecs":"hev1","url":"https://cdn.test/hevc.m4s"}}
        ],"audio_resource":[{"codecs":"mp4a.40.2","bandwidth":100,"url":"https://cdn.test/audio.m4s"}]}}}""")
        assertEquals(1, sources.size)
        assertEquals(720, sources.single().height)
        assertEquals("https://cdn.test/audio.m4s", sources.single().audioUrl)
    }

    @Test fun chinaDashAliasesAndNoSilentDownloads() {
        val sources = parse("""{"data":{"dash":{"video":[
            {"height":360,"codecid":7,"base_url":"https://cdn.test/v360"},
            {"height":720,"codecid":7,"baseUrl":"https://cdn.test/v720"}],
            "audio":[{"codecs":"mp4a.40.2","baseUrl":"https://cdn.test/a"}]}}}""")
        assertEquals(listOf(720, 360), sources.map { it.height })
        assertTrue(parse("""{"data":{"dash":{"video":[{"height":720,"baseUrl":"https://cdn.test/v"}]}}}""").isEmpty())
        assertTrue(parse("""{"data":{"durl":[{"url":"https://cdn.test/1.mp4"},{"url":"https://cdn.test/2.mp4"}]}}""").isEmpty())
    }

    @Test fun forwardsScopedSessionAndReportsSiteErrors() {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            assertEquals("321", r.url.queryParameter("ep_id"))
            assertEquals("web", r.url.queryParameter("platform"))
            assertEquals("session=test", r.header("Cookie"))
            assertEquals(BilibiliResolver.DESKTOP_AGENT, r.header("User-Agent"))
            Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"code":10004001,"message":"Region unavailable"}""".toResponseBody()).build()
        }.build()
        try {
            BilibiliResolver(client).resolve("https://www.bilibili.tv/en/play/123/321") { "session=test" }
            fail("Expected site error")
        } catch (e: java.io.IOException) { assertTrue(e.message!!.contains("Region unavailable")) }
    }
}
