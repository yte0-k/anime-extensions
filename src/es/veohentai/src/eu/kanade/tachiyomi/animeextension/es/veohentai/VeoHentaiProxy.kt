package eu.kanade.tachiyomi.animeextension.es.veohentai

import android.util.Base64
import android.util.Log
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.nanohttpd.protocols.http.IHTTPSession
import org.nanohttpd.protocols.http.NanoHTTPD
import org.nanohttpd.protocols.http.response.IStatus
import org.nanohttpd.protocols.http.response.Response
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Serves the video from the core player through OkHttp on localhost.
 *
 * Cloudflare challenges the TLS fingerprint of the app's mpv/FFmpeg build, so mpv cannot play
 * `r2.1hanime.com` directly even with the same headers that work for the downloader. OkHttp uses
 * the platform TLS stack, which Cloudflare accepts, and mpv only has to read plain HTTP from
 * localhost.
 */
internal object VeoHentaiProxy {
    private const val TAG = "VeoHentaiProxy"
    private const val PATH_PREFIX = "/stream/"
    private const val CDN_DOMAIN = "1hanime.com"
    private val SKIPPED_REQUEST_HEADERS = setOf(
        "host",
        "connection",
        "keep-alive",
        "proxy-connection",
        "te",
        "upgrade",
        "transfer-encoding",
        "content-length",
        "accept-encoding", // let OkHttp handle compression
        "remote-addr",
        "http-client-ip",
    )
    private val PASSED_RESPONSE_HEADERS = listOf(
        "Content-Range",
        "Accept-Ranges",
        "Last-Modified",
        "ETag",
        "Cache-Control",
        "Content-Disposition",
    )

    private var server: ProxyServer? = null
    private var lastPort = 0

    @Synchronized
    fun proxyUrl(client: OkHttpClient, target: String, headers: Headers): String {
        val active = server?.takeIf { it.isAlive } ?: start(client, lastPort, headers).also {
            server = it
            lastPort = it.listeningPort
        }
        active.fallbackHeaders = headers
        val token = Base64.encodeToString(
            target.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        return "http://127.0.0.1:${active.listeningPort}$PATH_PREFIX$token"
    }

    private fun start(client: OkHttpClient, preferredPort: Int, headers: Headers): ProxyServer {
        val upstream = streamingClient(client)
        val ports = if (preferredPort > 0) listOf(preferredPort, 0) else listOf(0)
        var failure: Exception? = null
        for (port in ports) {
            val candidate = ProxyServer(upstream, port, headers)
            try {
                candidate.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
                return candidate
            } catch (e: Exception) {
                failure = e
                candidate.stop()
            }
        }
        throw IllegalStateException("No se pudo iniciar el proxy de vídeo.", failure)
    }

    /**
     * The app's client has a CloudflareInterceptor that opens a WebView on a 403 and waits 30 s
     * before failing, which breaks video URLs. Keep its cookies, DNS and proxy, but stream over a
     * plain HTTP/1.1 connection without the interceptors.
     */
    private fun streamingClient(base: OkHttpClient): OkHttpClient = OkHttpClient.Builder()
        .cookieJar(base.cookieJar)
        .dns(base.dns)
        .proxy(base.proxy)
        .proxySelector(base.proxySelector)
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .addNetworkInterceptor { chain ->
            chain.proceed(
                chain.request().newBuilder()
                    .header("Accept-Encoding", "identity")
                    .header("Connection", "close")
                    .build(),
            )
        }
        .build()

    private fun decodeTarget(token: String): String? = try {
        String(
            Base64.decode(token, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING),
            Charsets.UTF_8,
        ).takeIf { raw ->
            val url = raw.toHttpUrlOrNull() ?: return@takeIf false
            url.host == CDN_DOMAIN || url.host.endsWith(".$CDN_DOMAIN")
        }
    } catch (e: IllegalArgumentException) {
        null
    }

    private class ProxyServer(
        private val client: OkHttpClient,
        port: Int,
        fallback: Headers,
    ) : NanoHTTPD("127.0.0.1", port) {
        @Volatile
        var fallbackHeaders: Headers = fallback

        override fun handle(session: IHTTPSession): Response {
            val method = session.method.name.uppercase()
            if (method != "GET" && method != "HEAD") {
                return textResponse(405, "Method Not Allowed", "Método no permitido.")
            }

            val token = session.uri.removePrefix(PATH_PREFIX).substringBefore('/')
            val target = decodeTarget(token)
                ?: return textResponse(400, "Bad Request", "URL no válida.")

            val requestHeaders = buildList<Pair<String, String>> {
                session.headers.forEach { (name, value) ->
                    // The extension headers replace mpv's own UA/Referer/Origin, which Cloudflare rejects.
                    if (name.lowercase() !in SKIPPED_REQUEST_HEADERS && fallbackHeaders[name] == null) {
                        add(name to value)
                    }
                }
                fallbackHeaders.forEach { (name, value) ->
                    if (name.lowercase() !in SKIPPED_REQUEST_HEADERS) add(name to value)
                }
            }

            val request = try {
                Request.Builder()
                    .url(target)
                    .apply { requestHeaders.forEach { (name, value) -> header(name, value) } }
                    .method(method, null)
                    .build()
            } catch (e: IllegalArgumentException) {
                return textResponse(400, "Bad Request", "Petición no válida.")
            }

            val upstream = try {
                client.newCall(request).execute()
            } catch (e: Exception) {
                Log.e(TAG, "Upstream failed: ${request.url.host}${request.url.encodedPath}", e)
                return textResponse(
                    502,
                    "Bad Gateway",
                    "No se pudo obtener el vídeo (${e.javaClass.simpleName}): ${e.message}",
                )
            }
            if (upstream.code !in 200..299) {
                Log.w(
                    TAG,
                    "Upstream ${upstream.code} for ${request.url.host}${request.url.encodedPath} " +
                        "cf=${upstream.header("Cf-Mitigated")}",
                )
            }

            val status = object : IStatus {
                override fun getDescription() = "${upstream.code} ${upstream.message}"
                override fun getRequestStatus() = upstream.code
            }
            val mimeType = upstream.body.contentType()?.toString() ?: "application/octet-stream"
            val isHead = method == "HEAD"
            // NanoHTTPD writes a body even for HEAD, so the HEAD response carries only its length.
            val length = if (isHead) {
                upstream.header("Content-Length")?.toLongOrNull() ?: -1
            } else {
                upstream.body.contentLength()
            }
            val data = if (isHead) {
                upstream.close()
                null
            } else {
                ClosingInputStream(upstream.body.byteStream(), upstream)
            }
            val response = if (length >= 0) {
                Response.newFixedLengthResponse(status, mimeType, data, if (isHead) 0 else length)
            } else {
                Response.newChunkedResponse(status, mimeType, data)
            }
            if (isHead && length >= 0) {
                response.addHeader("Content-Length", length.toString())
            }
            PASSED_RESPONSE_HEADERS.forEach { name ->
                upstream.header(name)?.let { response.addHeader(name, it) }
            }
            response.setUseGzip(false)
            return response
        }

        private fun textResponse(code: Int, reason: String, message: String): Response {
            val bytes = message.toByteArray(Charsets.UTF_8)
            val status = object : IStatus {
                override fun getDescription() = "$code $reason"
                override fun getRequestStatus() = code
            }
            return Response.newFixedLengthResponse(
                status,
                "text/plain; charset=utf-8",
                ByteArrayInputStream(bytes),
                bytes.size.toLong(),
            )
        }
    }

    private class ClosingInputStream(
        input: InputStream,
        private val response: okhttp3.Response,
    ) : FilterInputStream(input) {
        override fun close() {
            try {
                super.close()
            } finally {
                response.close()
            }
        }
    }
}
