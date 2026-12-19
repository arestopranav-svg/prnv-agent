package com.prnv.agent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.net.Socket

class ChatLoginTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun authTabGetsOnlyTheCloseSignal() {
        val response = callback(autoReturn = true)
        assertTrue(response.startsWith("HTTP/1.1 302 Found\r\n"))
        assertTrue(response.contains("\r\nLocation: ${ChatLogin.RETURN_SCHEME}://complete\r\n"))
    }

    @Test fun regularBrowserGetsInstructionsBeforeAppResumes() {
        val response = callback(autoReturn = false)
        assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"))
        assertFalse(response.contains("Location:"))
        assertTrue(response.endsWith(context.getString(R.string.return_to_finish)))
    }

    @Test fun closingAuthTabReleasesListenerForRetry() = runBlocking {
        val cancel = CompletableDeferred<() -> Unit>()
        val attempt = async(Dispatchers.IO) {
            runCatching {
                ChatLogin(context).login(openBrowser = { _, close ->
                    cancel.complete(close)
                    true
                }, awaitReturn = { fail("Canceled sign-in must not reach exchange") })
            }.exceptionOrNull()
        }
        withTimeout(5000) {
            cancel.await().invoke()
            assertTrue(attempt.await() is ChatLogin.Denied)
        }
        assertTrue(callback(autoReturn = true).startsWith("HTTP/1.1 302"))
    }

    @Test fun denialDoesNotStartAnExchange() {
        val response = callback(autoReturn = false, denied = true)
        assertTrue(response.endsWith(context.getString(R.string.login_cancelled)))
    }

    @Test fun switchingRequestsAccountSelectionWithoutSkippingTheCallbackCheck() {
        val response = callback(autoReturn = true, switching = true)
        assertTrue(response.startsWith("HTTP/1.1 302 Found"))
    }

    private class StopBeforeExchange : Exception()

    private fun callback(autoReturn: Boolean, denied: Boolean = false, switching: Boolean = false) = runBlocking {
        val browser = CompletableDeferred<android.net.Uri>()
        val resume = CompletableDeferred<Unit>()
        val result = async(Dispatchers.IO) {
            runCatching {
                ChatLogin(context).login(switching = switching, openBrowser = { uri, _ ->
                    browser.complete(uri)
                    autoReturn
                }, awaitReturn = {
                    resume.await()
                    throw StopBeforeExchange()
                })
            }.exceptionOrNull()
        }
        try {
            val url = withTimeout(5000) { browser.await() }
            val expected = requireNotNull(url.getQueryParameter("state"))
            // A stray request must not close the listener or trigger a redirect.
            assertEquals("", request("wrong-state", "code=ignored"))
            val query = if (denied) "error=access_denied&code=sample" else "code=sample"
            val response = request(expected, query)
            assertTrue(response.contains("Cache-Control: no-store"))
            assertTrue(response.contains("Referrer-Policy: no-referrer"))
            assertFalse(response.contains(expected))
            assertFalse(response.contains("sample"))
            resume.complete(Unit)
            val failure = withTimeout(5000) { result.await() }
            assertTrue(if (denied) failure is ChatLogin.Denied else failure is StopBeforeExchange)
            assertEquals(if (switching) "select_account" else null, url.getQueryParameter("prompt"))
            response
        } finally {
            resume.complete(Unit)
        }
    }

    private fun request(state: String, query: String) = Socket("127.0.0.1", 1455).use { socket ->
        socket.soTimeout = 3000
        val line = "GET /auth/callback?state=$state&$query HTTP/1.1\r\nHost: 127.0.0.1:1455\r\n\r\n"
        socket.getOutputStream().write(line.toByteArray())
        socket.getInputStream().bufferedReader().readText()
    }
}
