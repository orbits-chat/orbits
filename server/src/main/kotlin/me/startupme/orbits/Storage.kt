package me.startupme.orbits

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.model.S3Exception
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import java.net.URI
import java.time.Duration

data class StorageConfig(
    val bucket: String,
    val accessKey: String,
    val secretKey: String,
    val region: String = "us-east-1",
    val endpoint: String? = null,       // null = AWS S3
    val publicEndpoint: String? = null, // host clients use for presigned URLs; defaults to endpoint
)

/** The only S3 code path (D2, D6): presigned PUT/GET for clients, HEAD/DELETE and small texts for the server. */
class Storage(private val cfg: StorageConfig) : AutoCloseable {
    private val log = LoggerFactory.getLogger(Storage::class.java)
    private val credentials = StaticCredentialsProvider.create(AwsBasicCredentials.create(cfg.accessKey, cfg.secretKey))
    private val s3Config = S3Configuration.builder().pathStyleAccessEnabled(true).build()

    private val client = S3Client.builder()
        .region(Region.of(cfg.region))
        .credentialsProvider(credentials)
        .serviceConfiguration(s3Config)
        .httpClient(UrlConnectionHttpClient.create())
        // Default checksums since SDK 2.30 break several S3-compatible stores.
        .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
        .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
        .apply { cfg.endpoint?.let { endpointOverride(URI(it)) } }
        .build()

    private val presigner = S3Presigner.builder()
        .region(Region.of(cfg.region))
        .credentialsProvider(credentials)
        .serviceConfiguration(s3Config)
        .apply { (cfg.publicEndpoint ?: cfg.endpoint)?.let { endpointOverride(URI(it)) } }
        .build()

    /** Creates the bucket if missing. Retries while the store is still starting (e.g. under compose). */
    fun ensureBucket(attempts: Int = 30) {
        repeat(attempts) { i ->
            try {
                try {
                    client.headBucket { it.bucket(cfg.bucket) }
                } catch (e: S3Exception) {
                    if (e.statusCode() != 404) throw e
                    client.createBucket { it.bucket(cfg.bucket) }
                }
                return
            } catch (e: Exception) {
                if (i == attempts - 1) throw e
                log.info("waiting for object storage: {}", e.message)
                Thread.sleep(1000)
            }
        }
    }

    /** Returns the URL and the headers the client must send with its PUT. */
    fun presignPut(key: String, mime: String, size: Long, ttl: Duration): Pair<String, Map<String, String>> {
        val req = presigner.presignPutObject { p ->
            p.signatureDuration(ttl).putObjectRequest { it.bucket(cfg.bucket).key(key).contentType(mime).contentLength(size) }
        }
        // Browsers set Host and Content-Length themselves and refuse to have them set.
        val headers = req.signedHeaders()
            .filterKeys { !it.equals("host", true) && !it.equals("content-length", true) }
            .mapValues { it.value.first() }
        return req.url().toString() to headers
    }

    fun presignGet(key: String, name: String, mime: String, ttl: Duration): String {
        val disposition = if (mime in INLINE_TYPES) "inline" else "attachment"
        val encoded = java.net.URLEncoder.encode(name, Charsets.UTF_8).replace("+", "%20")
        return presigner.presignGetObject { p ->
            p.signatureDuration(ttl).getObjectRequest {
                it.bucket(cfg.bucket).key(key)
                    .responseContentType(mime)
                    .responseContentDisposition("$disposition; filename*=UTF-8''$encoded")
            }
        }.url().toString()
    }

    /** Size of the stored object, or null if it does not exist (yet). */
    suspend fun size(key: String): Long? = withContext(Dispatchers.IO) {
        try {
            client.headObject { it.bucket(cfg.bucket).key(key) }.contentLength()
        } catch (e: S3Exception) {
            if (e.statusCode() == 404) null else throw e
        }
    }

    /** Small server-side text objects only; null if missing. */
    suspend fun read(key: String): String? = withContext(Dispatchers.IO) {
        try {
            client.getObjectAsBytes { it.bucket(cfg.bucket).key(key) }.asUtf8String()
        } catch (e: S3Exception) {
            if (e.statusCode() == 404) null else throw e
        }
    }

    suspend fun write(key: String, text: String) {
        withContext(Dispatchers.IO) {
            client.putObject({ it.bucket(cfg.bucket).key(key).contentType("text/plain") }, software.amazon.awssdk.core.sync.RequestBody.fromString(text))
        }
    }

    suspend fun delete(keys: Collection<String>) = withContext(Dispatchers.IO) {
        keys.forEach { key -> runCatching { client.deleteObject { it.bucket(cfg.bucket).key(key) } }.onFailure { log.warn("delete {} failed", key, it) } }
    }

    override fun close() {
        client.close()
        presigner.close()
    }

    private companion object {
        // Shown in the browser; everything else downloads. Files are served from the storage origin, not the app's.
        val INLINE_TYPES = setOf("image/png", "image/jpeg", "image/gif", "image/webp", "video/mp4", "video/webm", "audio/mpeg", "audio/ogg")
    }
}
