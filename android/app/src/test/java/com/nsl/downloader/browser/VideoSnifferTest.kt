package com.nsl.downloader.browser

import org.junit.Assert.*
import org.junit.Test

class VideoSnifferTest {
    @Test fun repeatRequestRefreshesTheStreamWithoutAddingAnotherChoice() {
        val sniffer = VideoSniffer()
        var additions = 0
        sniffer.onNewVideo = { additions++ }
        val path = "https://media.test/playlist.m3u8"
        sniffer.consider("$path?v=old", null, mapOf("If-None-Match" to "old"))
        sniffer.consider("$path?v=new", null, mapOf("Accept" to "*/*"))
        sniffer.consider("$path?v=new", null, mapOf("Accept" to "application/vnd.apple.mpegurl"))
        val latest = sniffer.snapshot().single()
        assertEquals("$path?v=new", latest.url)
        assertEquals(mapOf("Accept" to "application/vnd.apple.mpegurl"), latest.headers)
        assertEquals(1, additions)
    }
}
