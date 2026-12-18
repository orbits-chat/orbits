package me.startupme.orbits

import com.google.protobuf.ByteString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.startupme.orbits.proto.v1.LinkPreview
import me.startupme.orbits.proto.v1.LinkPreviewRequest
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Flow
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.swing.text.MutableAttributeSet
import javax.swing.text.html.HTML
import javax.swing.text.html.HTMLEditorKit
import javax.swing.text.html.parser.ParserDelegator

class LinkPreviews(private val db: Db) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER)
        .proxy(HttpClient.Builder.NO_PROXY).version(HttpClient.Version.HTTP_1_1).build()
    private val limit = RateLimiter(max = 30, windowMillis = 60_000)
    private val concurrent = Semaphore(4)
    private val cache = LinkedHashMap<String, Pair<Long, LinkPreview>>(128, .75f, true)

    suspend fun get(p: Principal, r: LinkPreviewRequest): LinkPreview {
        val url = previewUri(r.url) ?: throw invalid("not a public HTTP URL")
        db.tx { dsl ->
            if (requireMember(dsl, r.conversationId, p.userId).e2ee) throw forbidden("no previews for encrypted conversations")
        }
        val key = url.toString()
        synchronized(cache) { cache[key]?.takeIf { it.first > now() } }?.let { return it.second }
        if (!limit.hit(p.userId.toString()) || !concurrent.tryAcquire()) throw rateLimited()
        try {
            val result = withContext(Dispatchers.IO) { fetchPreview(url) } ?: LinkPreview.getDefaultInstance()
            synchronized(cache) {
                cache[key] = (now() + 600_000L) to result
                if (cache.size > 128) cache.remove(cache.keys.first())
            }
            return result
        } finally { concurrent.release() }
    }

    private fun fetchPreview(url: URI): LinkPreview? = runCatching {
        val (pageUrl, mime, bytes) = fetch(url) ?: return null
        if (mime in RASTER) return LinkPreview.newBuilder().setImageMime(mime).setImage(ByteString.copyFrom(bytes)).build()
        if (mime != "text/html") return null
        val (title, image) = previewMeta(bytes.toString(Charsets.UTF_8))
        val result = LinkPreview.newBuilder().setTitle(title)
        val pic = image?.let { previewUri(pageUrl.resolve(it).toString()) }?.let(::fetch)
        if (pic != null && pic.mime in RASTER) result.setImageMime(pic.mime).setImage(ByteString.copyFrom(pic.bytes))
        result.build()
    }.getOrNull()

    private data class Fetched(val uri: URI, val mime: String, val bytes: ByteArray)

    private fun fetch(initial: URI): Fetched? {
        var url = initial
        repeat(3) {
            val host = url.host
            val result = SsrfGuard.during(host) {
                val addresses = InetAddress.getAllByName(host)
                if (addresses.any(Webhooks::isPrivate)) return@during null
                val req = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(4)).header("Accept", "text/html,image/*")
                    .header("User-Agent", "Mozilla/5.0 (compatible; OrbitsLinkPreview/1.0)").GET().build()
                val job = http.sendAsync(req) { info ->
                    val mime = previewMime(info.headers().firstValue("content-type").orElse(""))
                    val html = mime == "text/html"
                    val cap = if (info.statusCode() != 200) 0 else if (html) 2 * 1024 * 1024 else if (mime in RASTER) 512 * 1024 else 0
                    PreviewBody(cap, html || cap == 0)
                }
                try { job.get(5, TimeUnit.SECONDS) } finally { job.cancel(true) }
            } ?: return null
            val res = result
            if (res.statusCode() in 300..399) {
                val location = res.headers().firstValue("location").orElse(null) ?: return null
                url = previewUri(url.resolve(location).toString()) ?: return null
            } else {
                if (res.statusCode() != 200) return null
                val mime = previewMime(res.headers().firstValue("content-type").orElse(""))
                return Fetched(url, mime, res.body())
            }
        }
        return null
    }

    private companion object {
        val RASTER = setOf("image/jpeg", "image/png", "image/webp", "image/gif", "image/avif")
    }
}

private fun previewMime(value: String) = value.substringBefore(';').lowercase().trim()

/** Keep the HTML up to `</head>` (sites like YouTube put og tags ~800 KiB in); oversized images are discarded. */
private class PreviewBody(private val cap: Int, private val prefix: Boolean) : HttpResponse.BodySubscriber<ByteArray> {
    private val result = CompletableFuture<ByteArray>()
    private val bytes = ByteArrayOutputStream()
    private lateinit var upstream: Flow.Subscription
    override fun getBody() = result
    override fun onSubscribe(subscription: Flow.Subscription) {
        upstream = subscription
        if (cap > 0) subscription.request(1) else { onComplete(); subscription.cancel() }
    }
    override fun onNext(items: List<ByteBuffer>) {
        for (source in items) {
            val n = minOf(source.remaining(), cap - bytes.size())
            val chunk = ByteArray(n)
            source.get(chunk)
            bytes.write(chunk)
            val headDone = prefix && String(chunk, Charsets.ISO_8859_1).contains("</head", ignoreCase = true)
            if (source.hasRemaining() || (prefix && bytes.size() == cap) || headDone) {
                if (prefix) onComplete() else onError(IllegalArgumentException("preview image too large"))
                upstream.cancel()
                return
            }
        }
        upstream.request(1)
    }
    override fun onComplete() { result.complete(bytes.toByteArray()) }
    override fun onError(throwable: Throwable) { result.completeExceptionally(throwable) }
}

internal fun previewUri(value: String): URI? {
    if (value.length > 2048) return null
    val uri = runCatching { URI(value.substringBefore('#')) }.getOrNull() ?: return null
    val standardPort = when (uri.scheme?.lowercase()) { "https" -> 443; "http" -> 80; else -> return null }
    val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
    return uri.takeIf { it.userInfo == null && it.port in setOf(-1, standardPort) && '.' in host && !host.endsWith(".localhost") }
}

internal fun previewMeta(html: String): Pair<String, String?> {
    var title = ""
    var image: String? = null
    ParserDelegator().parse(StringReader(html), object : HTMLEditorKit.ParserCallback() {
        override fun handleSimpleTag(tag: HTML.Tag, attrs: MutableAttributeSet, pos: Int) {
            if (tag != HTML.Tag.META) return
            val field = attrs.getAttribute("property") ?: attrs.getAttribute(HTML.Attribute.NAME)
            val value = attrs.getAttribute(HTML.Attribute.CONTENT)?.toString()?.trim().orEmpty()
            if (field == "og:title" && value.isNotEmpty()) title = value.take(180)
            if (field == "og:image" && image == null && value.isNotEmpty()) image = value.takeIf { it.length <= 2048 }
        }
    }, true)
    return title to image
}
