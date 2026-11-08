package com.nsl.downloader

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.webkit.WebView
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.nsl.downloader.bilibili.BilibiliResolver
import com.nsl.downloader.data.AppDatabase
import com.nsl.downloader.data.DownloadStatus
import com.nsl.downloader.data.DownloadProgressBus
import com.nsl.downloader.player.PlayerActivity
import com.nsl.downloader.util.MediaStorage
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Opt-in live UI -> quality picker -> service -> shared-storage MP4 check. */
class BilibiliPipelineTest {
    @get:Rule val notifications: GrantPermissionRule = GrantPermissionRule.grant(
        *if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray())

    @Test fun thaiSiteAndVideoDownloadWithAudio(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Live test is opt-in", args.getString("bilibiliLive") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val dao = AppDatabase.getInstance(context).videoDao()
        val oldIds = dao.observeAllOnce().map { it.id }.toSet()
        fun web(view: View): WebView? = when (view) {
            is WebView -> view
            is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { web(view.getChildAt(it)) }
            else -> null
        }
        fun js(script: String): String {
            val latch = CountDownLatch(1)
            var value = ""
            scenario.onActivity { a -> web(a.findViewById(R.id.webViewContainer))!!.evaluateJavascript(script) {
                value = it; latch.countDown()
            } }
            assertTrue("JavaScript callback", latch.await(10, TimeUnit.SECONDS))
            return value
        }
        fun navigate(url: String) = scenario.onActivity { a ->
            a.findViewById<EditText>(R.id.urlBar).apply { setText(url); onEditorAction(EditorInfo.IME_ACTION_GO) }
        }
        suspend fun waitFor(timeout: Long = 60000, check: () -> Boolean) = withTimeout(timeout) {
            while (!check()) delay(500)
        }
        try {
            navigate("https://www.bilibili.tv/th/")
            waitFor { js("document.readyState") == "\"complete\"" && js("location.href").contains("bilibili.tv/th") }
            assertTrue(js("navigator.userAgent").contains("X11"))
            waitFor { js("document.querySelectorAll('a[href]').length").toIntOrNull()?.let { it > 5 } == true }
            assertFalse(js("document.body.innerText").contains("ERR_"))
            val pageUrl = args.getString("bilibiliPage")
                ?: "https://www.bilibili.tv/th/video/4800868529085440?bstar_from=bstar-web.ugc-video-detail.playlist.all"
            navigate("https://www.google.com/search?q=bilibili")
            waitFor { js("location.href.includes('/search?') && document.readyState === 'complete'") == "true" }
            // A link click must exercise WebViewClient navigation, not loadUrl.
            // Keep the target deterministic instead of depending on search rank.
            val quotedUrl = com.google.gson.Gson().toJson(pageUrl)
            js("(function(){var a=document.createElement('a');a.href=$quotedUrl;document.body.appendChild(a);a.click();})()")
            waitFor { js("document.readyState") == "\"complete\"" && js("location.href").contains("/video/") }
            waitFor { js("!!document.querySelector('video') && document.querySelector('video').currentTime > 1") == "true" }
            val expectedDurationMs = (js("document.querySelector('video').duration").toDouble() * 1000).toLong()
            Log.i("BilibiliLiveTest", "Opened from Google and played: $pageUrl; durationMs=$expectedDurationMs")
            scenario.onActivity { it.findViewById<View>(R.id.fabDownload).performClick() }
            val automation = instrumentation.uiAutomation
            waitFor { automation.rootInActiveWindow?.findAccessibilityNodeInfosByText("MP4 with audio")?.isNotEmpty() == true }
            val choices = automation.rootInActiveWindow.findAccessibilityNodeInfosByText("MP4 with audio")
            var choice: AccessibilityNodeInfo? = if (args.getString("bilibiliQuality") == "lowest") choices.last() else choices.first()
            val quality = choice?.text.toString()
            while (choice != null && !choice.isClickable) choice = choice.parent
            assertTrue("Select $quality", choice?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
            Log.i("BilibiliLiveTest", "Selected $quality")
            val row = withTimeout(900000) {
                var found = dao.observeAllOnce().firstOrNull { it.id !in oldIds }
                var lastPercent = -1
                while (found == null || found.status !in listOf(DownloadStatus.COMPLETED, DownloadStatus.FAILED)) {
                    delay(1000)
                    found = dao.observeAllOnce().firstOrNull { it.id !in oldIds }
                    val percent = found?.let { DownloadProgressBus.state.value[it.id]?.percent } ?: -1
                    if (percent != lastPercent) {
                        Log.i("BilibiliLiveTest", "Download ${found?.id}: ${found?.status} $percent%")
                        lastPercent = percent
                    }
                }
                found
            }
            assertEquals("Bilibili download completed", DownloadStatus.COMPLETED, row.status)
            assertEquals("BILIBILI", row.request.kind)
            val extractor = MediaExtractor()
            try {
                val uri = android.net.Uri.parse(row.localPath)
                extractor.setDataSource(context, uri, null)
                val mimes = (0 until extractor.trackCount).map { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty() }
                assertTrue(mimes.any { it.startsWith("video/") })
                assertTrue(mimes.any { it.startsWith("audio/") })
            } finally { extractor.release() }
            val retriever = MediaMetadataRetriever()
            try {
                MediaStorage.applyDataSource(retriever, context, row.localPath)
                val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
                assertTrue("Full video duration: $durationMs vs $expectedDurationMs",
                    kotlin.math.abs(durationMs - expectedDurationMs) < 2000)
                for (timeMs in listOf(2000L, durationMs / 2, durationMs - 10_000)) {
                    val frame = retriever.getFrameAtTime(timeMs * 1000)
                    assertNotNull("Decoded downloaded frame at $timeMs ms", frame)
                    frame?.recycle()
                }
            } finally { retriever.release() }
            // Exercise the actual offline player, including audio decoding and
            // seeking near the end of this almost three-hour video.
            ActivityScenario.launch<PlayerActivity>(Intent(context, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_PATH, row.localPath)
                .putExtra(PlayerActivity.EXTRA_ID, row.id)).use { playerScenario ->
                waitFor(30_000) {
                    var ready = false
                    playerScenario.onActivity {
                        ready = it.findViewById<PlayerView>(R.id.playerView).player != null
                    }
                    ready
                }
                for (targetMs in listOf(0L, expectedDurationMs / 2, expectedDurationMs - 10_000)) {
                    var beforeVideo = 0
                    var beforeAudio = 0
                    playerScenario.onActivity { activity ->
                        val player = activity.findViewById<PlayerView>(R.id.playerView).player as ExoPlayer
                        beforeVideo = player.videoDecoderCounters?.renderedOutputBufferCount ?: 0
                        beforeAudio = player.audioDecoderCounters?.renderedOutputBufferCount ?: 0
                        player.seekTo(targetMs)
                        player.play()
                    }
                    waitFor(30_000) {
                        var passed = false
                        playerScenario.onActivity { activity ->
                            val player = activity.findViewById<PlayerView>(R.id.playerView).player as ExoPlayer
                            player.playerError?.let { throw AssertionError("Offline playback failed", it) }
                            player.videoDecoderCounters?.ensureUpdated()
                            player.audioDecoderCounters?.ensureUpdated()
                            passed = player.currentPosition > targetMs + 1000 &&
                                (player.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > beforeVideo + 10 &&
                                (player.audioDecoderCounters?.renderedOutputBufferCount ?: 0) > beforeAudio + 10
                        }
                        passed
                    }
                }
            }
            val evidence = "PASS: $pageUrl\n$quality; ${row.fileSizeBytes} bytes; ${expectedDurationMs} ms\n${row.localPath}\nGoogle link; complete download; audio/video decoded at start, middle and end"
            Log.i("BilibiliLiveTest", evidence)
            File(context.getExternalFilesDir(null), "bilibili-verified.txt").writeText(
                evidence)
            automation.takeScreenshot()?.let { bitmap ->
                File(context.getExternalFilesDir(null), "bilibili-library.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
        } finally { scenario.close() }
    }
}
