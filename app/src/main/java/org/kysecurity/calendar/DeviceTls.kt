package org.kysecurity.calendar

import android.net.http.X509TrustManagerExtensions
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.kysecurity.calendar.core.floorTls
import java.security.KeyStore
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * The production HTTP client for one Calendar origin: HTTPS only, the platform trust store plus
 * [org.kysecurity.calendar.core.CertFloor] for that host, and no redirects, so a bearer token
 * never follows a response to another host.
 */
object DeviceTls {
    fun client(origin: String): OkHttpClient {
        val url = origin.toHttpUrl()
        if (!url.isHttps) throw CertificateException("Calendar origins are HTTPS only")
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        val base = tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            ?: throw CertificateException("No system X509TrustManager available")
        val ext = X509TrustManagerExtensions(base)
        val ctx = floorTls(base) { chain, authType -> ext.checkServerTrusted(chain, authType, url.host) }
            .contextFor(url.host, null) ?: throw CertificateException("No TLS policy for ${url.host}")
        return OkHttpClient.Builder()
            .sslSocketFactory(ctx.socketFactory, ctx.trustManager)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
