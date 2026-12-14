package app.twinfile

import app.twinfile.net.HttpClientFactory
import app.twinfile.cloud.CloudHttp
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class HttpClientFactoryTest {
    @Test fun rejectsHttpBeforeSending() {
        MockWebServer().use { server ->
            server.start()
            val client = HttpClientFactory.secure { followSslRedirects(true) }
            assertFalse(client.followSslRedirects)
            val error = runCatching { client.newCall(Request.Builder().url(server.url("/")).build()).execute().close() }.exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun permitsHttpsButDoesNotFollowDowngrade() {
        TestHttps().use { tls ->
            MockWebServer().use { plain ->
                plain.start()
                tls.server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", plain.url("/")))
                tls.server.enqueue(MockResponse().setBody("ok"))
                val client = tls.client(redirects = true)
                client.newCall(Request.Builder().url(tls.server.url("/")).build()).execute().use { assertEquals(302, it.code) }
                client.newCall(Request.Builder().url(tls.server.url("/ok")).build()).execute().use { assertEquals("ok", it.body!!.string()) }
                assertEquals(0, plain.requestCount)
            }
        }
    }

    @Test fun cloudRejectsHttpBeforeAcquiringToken() {
        MockWebServer().use { server ->
            server.start()
            var acquired = false
            val cloud = CloudHttp(server.url("/"), { acquired = true; "token" })
            assertTrue(runCatching { cloud.request(server.url("/")).close() }.isFailure)
            assertFalse(acquired)
            assertEquals(0, server.requestCount)
        }
    }
}
