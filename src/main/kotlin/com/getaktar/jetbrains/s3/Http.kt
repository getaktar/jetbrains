package com.getaktar.jetbrains.s3

import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** One HTTP call, as the S3 client needs it. Tests can pass their own. */
class HttpRequestData(
    val url: String,
    val method: String,
    val headers: Map<String, String>,
    val body: ByteArray? = null,
    val timeoutMs: Long? = null,
)

class HttpResponseData(
    val status: Int,
    /** Lowercased names, first value of each. */
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    val text: String get() = String(body, Charsets.UTF_8)

    fun header(name: String): String? = headers[name.lowercase()]
}

/** Sends a request; throws an IOException (or a timeout) only when no HTTP answer came back at all. */
fun interface HttpTransport {
    fun send(request: HttpRequestData): HttpResponseData
}

/**
 * The JDK's HTTP client over HTTP/1.1, through the proxy the IDE set up
 * (the IDE installs its proxy settings as the default `ProxySelector`).
 */
class JavaHttpTransport(proxySelector: ProxySelector? = ProxySelector.getDefault()) : HttpTransport {
    private val client: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(30))
        .followRedirects(HttpClient.Redirect.NEVER)
        .apply { if (proxySelector != null) proxy(proxySelector) }
        .build()

    override fun send(request: HttpRequestData): HttpResponseData {
        val builder = HttpRequest.newBuilder(URI.create(request.url))
        val body = request.body
        val publisher = if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(body)
        builder.method(request.method, publisher)
        for ((name, value) in request.headers) {
            // The JDK sets these itself from the URL and the body.
            if (name.equals("host", ignoreCase = true) || name.equals("content-length", ignoreCase = true)) continue
            builder.header(name, value)
        }
        request.timeoutMs?.let { if (it > 0) builder.timeout(Duration.ofMillis(it)) }
        val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
        val headers = LinkedHashMap<String, String>()
        for ((name, values) in response.headers().map()) {
            if (values.isNotEmpty()) headers[name.lowercase()] = values[0]
        }
        return HttpResponseData(response.statusCode(), headers, response.body() ?: ByteArray(0))
    }
}
