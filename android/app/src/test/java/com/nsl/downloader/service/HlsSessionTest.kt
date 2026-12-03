package com.nsl.downloader.service

import java.net.ServerSocket
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class HlsSessionTest {
    @Test fun playlistCookieIsRequiredScopedAndIsolatedPerDownload() = runBlocking {
        val server = ServerSocket(0)
        val forbidden = AtomicInteger()
        val leaked = AtomicInteger()
        val bytes = byteArrayOf(71, 1, 2)
        val serving = Thread {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: java.net.SocketException) { break }
                socket.use {
                    val reader = it.getInputStream().bufferedReader()
                    val path = reader.readLine().substringAfter(' ').substringBefore(' ')
                    val headers = generateSequence { reader.readLine() }.takeWhile { line -> line.isNotEmpty() }.toList()
                    val hasCookie = headers.any { line -> line.equals("Cookie: media=fixture", true) }
                    var status = "200 OK"
                    val body = when (path) {
                        "/master" -> "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=100\n/quality".toByteArray()
                        "/quality" -> {
                            if (hasCookie) leaked.incrementAndGet()
                            "#EXTM3U\n#EXTINF:4,\n/chunks/one.ts\n#EXT-X-ENDLIST".toByteArray()
                        }
                        else -> if (hasCookie) bytes else {
                            forbidden.incrementAndGet()
                            status = "403 Forbidden"
                            "Forbidden".toByteArray()
                        }
                    }
                    val cookie = if (path == "/master") "Set-Cookie: media=fixture; Path=/chunks/; HttpOnly\r\n" else ""
                    it.getOutputStream().apply {
                        write("HTTP/1.1 $status\r\n${cookie}Content-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(body)
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val base = "http://127.0.0.1:${server.localPort}"
        val hls = HlsDownloader(OkHttpClient())
        val file = File.createTempFile("session", ".ts")
        try {
            assertTrue(hls.session("$base/master").download("$base/master", file, emptyMap()) { _, _ -> })
            assertArrayEquals(bytes, file.readBytes())
            ResumeLog.clear(file)
            try {
                hls.session("$base/quality").download("$base/quality", file, emptyMap()) { _, _ -> }
                fail("A separate download must not inherit the first session")
            } catch (e: HlsFailure) {
                assertEquals(403, e.status)
                assertEquals("Video segment HTTP 403", e.message)
            }
            assertEquals(1, forbidden.get())
            assertEquals(0, leaked.get())
        } finally {
            server.close()
            serving.join(1000)
            file.delete()
            ResumeLog.clear(file)
        }
    }
}
