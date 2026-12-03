package com.nsl.downloader

import android.Manifest
import android.os.Build
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.nsl.downloader.data.AppDatabase
import com.nsl.downloader.data.DownloadStatus
import com.nsl.downloader.data.VideoEntity
import com.nsl.downloader.service.DownloadPartials
import com.nsl.downloader.service.DownloadService
import com.nsl.downloader.service.ResumeLog
import com.nsl.downloader.service.ResumeState
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Opt-in network test. Only downloads enough of each movie to verify startup and resume. */
class HlsStartupTest {
    @get:Rule val notifications: GrantPermissionRule = GrantPermissionRule.grant(
        *if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
    )

    @Test fun deniedSegmentStopsTheJobAndKeepsItsSourcePage() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dao = AppDatabase.getInstance(context).videoDao()
        val server = java.net.ServerSocket(0)
        val denied = java.util.concurrent.atomic.AtomicInteger()
        val worker = Thread {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: java.net.SocketException) { break }
                socket.use {
                    val reader = it.getInputStream().bufferedReader()
                    val path = reader.readLine().orEmpty().substringAfter(' ').substringBefore(' ')
                    while (!reader.readLine().isNullOrEmpty()) { /* consume request headers */ }
                    val playlist = path == "/video.m3u8"
                    if (!playlist) denied.incrementAndGet()
                    val body = if (playlist) "#EXTM3U\n#EXTINF:4,\npart.ts\n#EXT-X-ENDLIST" else "Forbidden"
                    val status = if (playlist) "200 OK" else "403 Forbidden"
                    it.getOutputStream().write(("HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\n" +
                        "Connection: close\r\n\r\n$body").toByteArray())
                }
            }
        }.apply { isDaemon = true; start() }
        val title = "Denied segment ${System.nanoTime()}"
        val base = "http://127.0.0.1:${server.localPort}"
        ActivityScenario.launch(MainActivity::class.java).use {
            try {
                DownloadService.start(context, "$base/video.m3u8", title, pageUrl = "$base/watch")
                withTimeout(20_000L) {
                    while (dao.observeAllOnce().none { it.title == title && it.forbidden }) delay(100)
                }
                val failed = dao.observeAllOnce().single { it.title == title }
                assertEquals("Video segment HTTP 403", failed.failureReason)
                assertEquals("$base/watch", failed.request.pageUrl)
                assertEquals(1, denied.get())
            } finally {
                dao.observeAllOnce().firstOrNull { it.title == title }?.let { row -> DownloadService.cancel(context, row.id) }
                server.close()
                worker.join(1000)
            }
        }
    }

    @Test fun selectedMoviesStartTogetherAndFailedRowsResume() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val pages = args.getString("moviePages")
        assumeTrue("Supply moviePages to run the live test", !pages.isNullOrBlank())
        val quality = args.getString("quality") ?: "720p"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val dao = AppDatabase.getInstance(context).videoDao()
        val originalIds = dao.observeAllOnce().map { it.id }.toSet()
        val rows = mutableListOf<VideoEntity>()
        suspend fun until(check: suspend () -> Boolean) = withTimeout(90_000L) {
            while (!check()) delay(300)
        }
        fun checkpoint(id: Long): Int {
            val output = File(DownloadPartials.forVideo(context, id), "media.ts")
            return (ResumeLog.read(output) as? ResumeState.Segments)?.segments ?: 0
        }
        fun assertActive(row: VideoEntity?) {
            assertNotNull(row)
            assertFalse("Download failed: ${row?.failureReason}", row?.status == DownloadStatus.FAILED)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            suspend fun selectQuality(code: String) {
                // Wait for the page's actual player before tapping the normal Download button.
                var lastDocument = ""
                until {
                    val done = kotlinx.coroutines.CompletableDeferred<Boolean>()
                    scenario.onActivity { activity ->
                        val container = activity.findViewById<android.widget.FrameLayout>(R.id.webViewContainer)
                        val web = (0 until container.childCount).map { container.getChildAt(it) }
                            .filterIsInstance<android.webkit.WebView>().single { it.visibility == View.VISIBLE }
                        web.evaluateJavascript("!!(window.hls && window.hls.url && window.hls.media)") {
                            val document = "${web.url?.substringBefore('?')} ready=$it title=${web.title?.take(32)}"
                            if (document != lastDocument) android.util.Log.i("HlsStartupTest", document)
                            lastDocument = document
                            done.complete(it == "true" && web.title.orEmpty().contains(code, ignoreCase = true))
                        }
                    }
                    done.await()
                }
                scenario.onActivity { it.findViewById<View>(R.id.fabDownload).performClick() }
                until {
                    val option = instrumentation.uiAutomation.rootInActiveWindow
                        ?.findAccessibilityNodeInfosByText(quality)?.firstOrNull()
                    option?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                }
                android.util.Log.i("HlsStartupTest", "Selected $quality for $code")
            }
            try {
                for (page in pages!!.split(',')) {
                    val code = Regex("[a-zA-Z]+-[0-9]+").find(page.substringAfterLast('/'))!!.value
                    android.util.Log.i("HlsStartupTest", "Opening $code")

                    scenario.onActivity { activity ->
                        activity.findViewById<BottomNavigationView>(R.id.bottomNav).selectedItemId = R.id.nav_browser
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity { activity ->
                        activity.findViewById<EditText>(R.id.urlBar).apply {
                            setText(page)
                            onEditorAction(EditorInfo.IME_ACTION_GO)
                        }
                    }
                    selectQuality(code)
                    until {
                        val row = dao.observeAllOnce().firstOrNull { r ->
                            r.id !in originalIds && r.title.contains(code, ignoreCase = true) && rows.none { it.id == r.id }
                        }
                        if (row != null) rows.add(row)
                        row != null
                    }
                    if (rows.size == 1 && args.getString("measureSpeed") == "true") {
                        val file = File(DownloadPartials.forVideo(context, rows.first().id), "media.ts")
                        until { assertActive(dao.getById(rows.first().id)); checkpoint(rows.first().id) >= 4 }
                        val start = android.os.SystemClock.elapsedRealtime()
                        val before = file.length()
                        until { assertActive(dao.getById(rows.first().id)); file.length() - before >= 64L * 1024 * 1024 }
                        val elapsed = android.os.SystemClock.elapsedRealtime() - start
                        android.util.Log.i("HlsStartupTest", "Throughput: ${file.length()-before} committed bytes in ${elapsed} ms ($quality)")
                    }
                }
                until { rows.all { assertActive(dao.getById(it.id)); checkpoint(it.id) >= 4 } }
                rows.forEach { DownloadService.pause(context, it.id) }
                until { rows.all { dao.getById(it.id)?.status == DownloadStatus.PAUSED &&
                    it.id !in DownloadService.runningIds() } }
                val paused = rows.associate { it.id to checkpoint(it.id) }
                for (row in rows) {
                    val saved = dao.getById(row.id)!!
                    val headers = saved.request.headers + mapOf("If-None-Match" to "\"fixture\"",
                        "Range" to "bytes=32-63", "Accept-Encoding" to "gzip, br")
                    if (row.id == rows.first().id) {
                        val failed = saved.copy(status = DownloadStatus.FAILED, failureReason = "Video segment HTTP 403")
                        dao.update(failed)
                        scenario.onActivity { it.reopenDownloadPage(failed) }
                        selectQuality(row.title.substringBefore(' '))
                    } else {
                        dao.update(saved.copy(status = DownloadStatus.FAILED,
                            request = saved.request.copy(headers = headers), failureReason = "test"))
                        DownloadService.retry(context, row.id)
                    }
                }
                until { rows.all { checkpoint(it.id) >= paused.getValue(it.id) + 4 } }
                rows.forEach {
                    val resumed = dao.getById(it.id)!!
                    assertActive(resumed)
                    assertNull(resumed.failureReason)
                    android.util.Log.i("HlsStartupTest", "Row ${it.id}: ${paused[it.id]} -> ${checkpoint(it.id)} segments")
                }
            } finally {
                rows.forEach { DownloadService.cancel(context, it.id) }
            }
        }
    }
}
