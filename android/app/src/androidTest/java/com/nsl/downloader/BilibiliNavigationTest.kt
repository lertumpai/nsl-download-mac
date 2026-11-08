package com.nsl.downloader

import android.Manifest
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.WebView
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.nsl.downloader.bilibili.BilibiliResolver
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BilibiliNavigationTest {
    @get:Rule val notifications: GrantPermissionRule = GrantPermissionRule.grant(
        *if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray())

    private val videoUrl = "https://www.bilibili.tv/th/video/4800868529085440?bstar_from=bstar-web.ugc-video-detail.playlist.all"

    private fun web(view: View): WebView? = when (view) {
        is WebView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { web(view.getChildAt(it)) }
        else -> null
    }

    private fun navigate(activity: MainActivity, url: String) {
        activity.findViewById<EditText>(R.id.urlBar).apply {
            setText(url)
            onEditorAction(EditorInfo.IME_ACTION_GO)
        }
    }

    @Test fun previousPageCallbackCannotReplaceBilibiliNavigation() {
        assumeTrue(Build.VERSION.SDK_INT >= 26)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val view = web(activity.findViewById(R.id.webViewContainer))!!
                navigate(activity, videoUrl)
                assertEquals(BilibiliResolver.DESKTOP_AGENT, view.settings.userAgentString)
                // A callback from the home page can already be queued when the
                // user submits Bilibili. It must not reload that previous page.
                view.webViewClient.onPageStarted(view, "https://www.google.com/", null)
                assertEquals(BilibiliResolver.DESKTOP_AGENT, view.settings.userAgentString)
            }
        }
    }

    @Test fun exactVideoOpensImmediatelyAfterLaunch() = checkVideoNavigation(false)

    @Test fun linkFromGoogleOpensExactVideo() = checkVideoNavigation(true)

    private fun checkVideoNavigation(fromGoogle: Boolean) {
        assumeTrue("Live test is opt-in",
            InstrumentationRegistry.getArguments().getString("bilibiliLive") == "true")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun js(script: String): String {
                val done = CountDownLatch(1)
                var value = ""
                scenario.onActivity { activity ->
                    web(activity.findViewById(R.id.webViewContainer))!!.evaluateJavascript(script) {
                        value = it
                        done.countDown()
                    }
                }
                assertTrue("JavaScript callback", done.await(10, TimeUnit.SECONDS))
                return value
            }
            if (fromGoogle) {
                scenario.onActivity { navigate(it, "https://www.google.com/search?q=bilibili") }
                val until = android.os.SystemClock.elapsedRealtime() + 30_000
                while (android.os.SystemClock.elapsedRealtime() < until &&
                    js("location.href.includes('/search?') && document.readyState === 'complete'") != "true") {
                    Thread.sleep(250)
                }
                assertTrue(js("navigator.userAgent").contains("Mobile"))
                // Use a deterministic destination on the real Google document:
                // this exercises shouldOverrideUrlLoading, unlike the URL bar.
                js("""(function(){var a=document.createElement('a');a.href='$videoUrl';document.body.appendChild(a);a.click();})()""")
            } else {
                // Deliberately do not wait for the initial Google page to finish.
                scenario.onActivity { navigate(it, videoUrl) }
            }
            val deadline = android.os.SystemClock.elapsedRealtime() + 60_000
            var playing = false
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                playing = js("""
                    (function() {
                        var v = document.querySelector('video');
                        return location.href.indexOf('/video/4800868529085440') >= 0 &&
                            !!v && v.readyState >= 2 && v.currentTime > 1 && !v.paused;
                    })()
                """.trimIndent()) == "true"
                if (playing) break
                Thread.sleep(500)
            }
            assertTrue("Video must load and play; current URL: ${js("location.href")}", playing)
            assertFalse(js("document.body.innerText").contains("ERR_"))

            fun awaitUrl(expected: String) {
                val until = android.os.SystemClock.elapsedRealtime() + 30_000
                while (android.os.SystemClock.elapsedRealtime() < until) {
                    if (js("location.href") == "\"$expected\"") return
                    Thread.sleep(250)
                }
                fail("Expected $expected; current URL: ${js("location.href")}")
            }
            scenario.onActivity { navigate(it, "https://www.google.com/") }
            awaitUrl("https://www.google.com/")
            assertTrue(js("navigator.userAgent").contains("Mobile"))
            scenario.onActivity { it.findViewById<View>(R.id.btnBack).performClick() }
            awaitUrl(videoUrl)
            assertTrue(js("navigator.userAgent").contains("X11"))
            scenario.onActivity { it.findViewById<View>(R.id.btnForward).performClick() }
            awaitUrl("https://www.google.com/")
            assertTrue(js("navigator.userAgent").contains("Mobile"))
        }
    }
}
