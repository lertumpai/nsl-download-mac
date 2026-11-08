package com.nsl.downloader

import android.Manifest
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.rule.GrantPermissionRule
import com.nsl.downloader.bilibili.BilibiliResolver
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class BrowserPopupTest {
    @get:Rule val notifications = GrantPermissionRule.grant(
        *if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray())

    @Test fun blankPopupPreservesOpenerPostAndClose() = checkPopup(false)

    @Test fun desktopPopupKeepsItsIdentityThroughLogin() = checkPopup(true)

    private fun checkPopup(desktop: Boolean) {
        val posted = AtomicReference("")
        val callbackAgent = AtomicReference("")
        val server = ServerSocket(0)
        val origin = "http://127.0.0.1:${server.localPort}"
        val parent = """
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <button style="position:fixed;inset:0;width:100%;height:100%" onclick="
              var p=window.open('about:blank','login');
              window.popupOpened=!!p;
              if(p) { p.document.write('<form method=POST action=$origin/callback><input name=state value=fixture-state></form>');
                p.document.forms[0].submit(); }
            ">Sign in</button>
            <script>window.addEventListener('message',function(e){
              if(e.origin==='$origin') window.loginResult=e.data;
            });</script>
        """.trimIndent()
        Thread {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use {
                    runCatching {
                        val reader = it.getInputStream().bufferedReader()
                        val request = reader.readLine().orEmpty()
                        var length = 0
                        var agent = ""
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Content-Length:", true)) length = line.substringAfter(':').trim().toInt()
                            if (line.startsWith("User-Agent:", true)) agent = line.substringAfter(':').trim()
                        }
                        val body = CharArray(length)
                        var read = 0
                        while (read < length) {
                            val n = reader.read(body, read, length - read)
                            if (n < 0) break
                            read += n
                        }
                        val html = if (request.startsWith("POST /callback")) {
                            posted.set(String(body))
                            callbackAgent.set(agent)
                            "<script>window.opener.postMessage('authenticated','$origin');window.close();</script>"
                        } else parent
                        val bytes = html.toByteArray()
                        it.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(bytes); flush()
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var opener: WebView
                scenario.onActivity {
                    opener = it.findViewById<FrameLayout>(R.id.webViewContainer).getChildAt(0) as WebView
                    opener.stopLoading()
                    if (desktop) opener.settings.userAgentString = BilibiliResolver.DESKTOP_AGENT
                    opener.loadUrl("$origin/parent")
                }
                fun js(script: String): String {
                    val done = CountDownLatch(1)
                    var result = ""
                    scenario.onActivity { opener.evaluateJavascript(script) { result = it; done.countDown() } }
                    assertTrue(done.await(5, TimeUnit.SECONDS))
                    return result
                }
                fun waitFor(check: () -> Boolean) {
                    val deadline = SystemClock.elapsedRealtime() + 15_000
                    while (!check() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
                    assertTrue("Popup login did not complete", check())
                }
                waitFor { js("location.href.endsWith('/parent') && document.readyState==='complete'") == "true" }
                // Dispatch a real touch so Chromium grants window.open a user gesture.
                scenario.onActivity {
                    val down = SystemClock.uptimeMillis()
                    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        val event = MotionEvent.obtain(down, down + 50, action, opener.width / 2f, opener.height / 2f, 0)
                        opener.dispatchTouchEvent(event)
                        event.recycle()
                    }
                }
                waitFor { js("window.loginResult") == "\"authenticated\"" }
                assertEquals("state=fixture-state", posted.get())
                if (desktop) assertEquals(BilibiliResolver.DESKTOP_AGENT, callbackAgent.get())
                waitFor {
                    var restored = false
                    scenario.onActivity {
                        restored = it.findViewById<TextView>(R.id.btnTabCount).text.toString() == "1" &&
                            opener.visibility == View.VISIBLE
                    }
                    restored
                }
            }
        } finally { server.close() }
    }
}
