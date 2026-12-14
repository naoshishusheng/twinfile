package app.twinfile.net

import okhttp3.OkHttpClient
import java.io.IOException

/** Default HTTP transport policy. Cleartext WebDAV is an explicit exception in WebDavSource. */
internal object HttpClientFactory {
    fun secure(configure: OkHttpClient.Builder.() -> Unit = {}): OkHttpClient {
        val builder = OkHttpClient.Builder().apply(configure)
        // Apply the policy after customization, and check both initial and network requests.
        builder.followSslRedirects(false)
        builder.interceptors().add(0, okhttp3.Interceptor { chain ->
            if (!chain.request().url.isHttps) throw IOException("拒绝未加密的网络请求")
            chain.proceed(chain.request())
        })
        builder.addNetworkInterceptor { chain ->
            if (!chain.request().url.isHttps) throw IOException("拒绝未加密的网络请求")
            chain.proceed(chain.request())
        }
        return builder.build()
    }
}
