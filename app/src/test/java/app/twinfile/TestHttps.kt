package app.twinfile

import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import app.twinfile.net.HttpClientFactory
import java.util.concurrent.TimeUnit

internal class TestHttps : java.io.Closeable {
    private val cert = HeldCertificate.Builder().commonName("localhost")
        .addSubjectAlternativeName("localhost").addSubjectAlternativeName("127.0.0.1").build()
    private val serverCerts = HandshakeCertificates.Builder().heldCertificate(cert).build()
    private val clientCerts = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
    val server = MockWebServer().apply { useHttps(serverCerts.sslSocketFactory(), false); start() }
    fun client(redirects: Boolean = false) = HttpClientFactory.secure {
        sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager)
        followRedirects(redirects)
        readTimeout(5, TimeUnit.SECONDS)
    }
    override fun close() = server.close()
}
