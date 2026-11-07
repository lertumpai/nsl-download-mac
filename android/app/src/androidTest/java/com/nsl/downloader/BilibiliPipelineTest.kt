package com.nsl.downloader

import android.Manifest
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.webkit.WebView
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.nsl.downloader.bilibili.BilibiliResolver
import com.nsl.downloader.data.AppDatabase
import com.nsl.downloader.data.DownloadStatus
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
            navigate(args.getString("bilibiliPage") ?: "https://www.bilibili.tv/th/video/2046428980")
            waitFor { js("document.readyState") == "\"complete\"" && js("location.href").contains("/video/") }
            scenario.onActivity { it.findViewById<View>(R.id.fabDownload).performClick() }
            val automation = instrumentation.uiAutomation
            waitFor { automation.rootInActiveWindow?.findAccessibilityNodeInfosByText("MP4 with audio")?.isNotEmpty() == true }
            val choices = automation.rootInActiveWindow.findAccessibilityNodeInfosByText("MP4 with audio")
            var choice: AccessibilityNodeInfo? = choices.last()
            while (choice != null && !choice.isClickable) choice = choice.parent
            assertTrue("Select lowest available quality", choice?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
            val row = withTimeout(300000) {
                var found = dao.observeAllOnce().firstOrNull { it.id !in oldIds }
                while (found == null || found.status !in listOf(DownloadStatus.COMPLETED, DownloadStatus.FAILED)) {
                    delay(1000)
                    found = dao.observeAllOnce().firstOrNull { it.id !in oldIds }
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
                assertTrue(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong() > 5000)
                assertNotNull("Decoded downloaded video frame", retriever.getFrameAtTime(2_000_000))
            } finally { retriever.release() }
            File(context.getExternalFilesDir(null), "bilibili-verified.txt").writeText(
                "Thai homepage loaded; desktop UA; quality picker; download completed; video + audio; decoded frame\n${row.localPath}\n${row.fileSizeBytes} bytes\n")
            automation.takeScreenshot()?.let { bitmap ->
                File(context.getExternalFilesDir(null), "bilibili-library.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
        } finally { scenario.close() }
    }
}
