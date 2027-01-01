package me.startupme.orbits

import com.google.protobuf.util.JsonFormat
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.staticResources
import io.ktor.server.netty.Netty
import kotlinx.coroutines.sync.withPermit
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.header
import io.ktor.server.response.respond
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.metrics.micrometer.MicrometerMetrics
import io.ktor.server.websocket.WebSockets
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** One binary, roles chosen at start (docs/notifications.md section 4): core, push-gateway, or both. */
/** Set by the image build (Dockerfile ARG VERSION); "dev" elsewhere. */
val VERSION: String = System.getenv("ORBITS_VERSION")?.takeIf { it.isNotBlank() } ?: "dev"

private suspend fun ApplicationCall.respondHealth() {
    response.header("X-Orbits-Version", VERSION)
    response.header("Cache-Control", "no-store")
    respondText("ok")
}

fun main() {
    val env = System.getenv()
    LoggerFactory.getLogger("orbits").info("orbits {} starting", VERSION)
    val roles = (env["ORBITS_ROLES"] ?: "core").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    require(roles.isNotEmpty() && roles.all { it == "core" || it == "push-gateway" }) { "ORBITS_ROLES must be core, push-gateway, or both" }
    val port = env["ORBITS_PORT"]?.toInt() ?: 8080

    val gateway = if ("push-gateway" in roles) {
        PushGateway(env["ORBITS_GATEWAY_KEYS"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
            PushGateway.loadApps(env["ORBITS_GATEWAY_APPS"]))
    } else null

    val services = if ("core" in roles) {
        // The development defaults of earlier compose files must never reach a server people can reach.
        val insecure = listOf(env["ORBITS_DB_PASSWORD"] ?: "orbits", env["ORBITS_S3_SECRET_KEY"].orEmpty()).any { it in setOf("orbits", "orbits-secret-change-me") }
        require(!insecure || env["ORBITS_INSECURE_DEFAULTS"].toBoolean()) {
            "refusing to start with default passwords: run scripts/setup.sh (or set ORBITS_INSECURE_DEFAULTS=true for a throwaway dev setup)"
        }
        val db = Db.connect(
            url = env["ORBITS_DB_URL"] ?: "jdbc:postgresql://localhost:5432/orbits",
            user = env["ORBITS_DB_USER"] ?: "orbits",
            password = env["ORBITS_DB_PASSWORD"] ?: "orbits",
            poolSize = env["ORBITS_DB_POOL"]?.toInt() ?: 20,
        )
        val storage = Storage(StorageConfig(
            bucket = env["ORBITS_S3_BUCKET"] ?: "orbits",
            accessKey = env["ORBITS_S3_ACCESS_KEY"] ?: error("ORBITS_S3_ACCESS_KEY is required"),
            secretKey = env["ORBITS_S3_SECRET_KEY"] ?: error("ORBITS_S3_SECRET_KEY is required"),
            region = env["ORBITS_S3_REGION"] ?: "us-east-1",
            endpoint = env["ORBITS_S3_ENDPOINT"],
            publicEndpoint = env["ORBITS_S3_PUBLIC_ENDPOINT"],
        )).also { it.ensureBucket() }
        // "url=key,url=key"; with an in-process gateway and nothing configured, core talks to it over localhost.
        val gateways = env["ORBITS_PUSH_GATEWAYS"].orEmpty().split(',').mapNotNull { entry ->
            entry.trim().takeIf { it.isNotEmpty() }?.split('=', limit = 2)?.let { (url, key) -> url.trimEnd('/') to key }
        }.toMap().ifEmpty { gateway?.let { mapOf("http://127.0.0.1:$port" to env.getValue("ORBITS_GATEWAY_KEYS").split(',').first().trim()) } ?: emptyMap() }
        val settings = Settings(
            openSignup = env["ORBITS_OPEN_SIGNUP"].toBoolean(),
            openWorkspaceCreation = env["ORBITS_OPEN_WORKSPACE_CREATION"].toBoolean(),
            moderatorDeletion = ModeratorDeletion.valueOf((env["ORBITS_MODERATOR_DELETION"] ?: "workspace").trim().uppercase()),
            sessionIdleDays = env["ORBITS_SESSION_IDLE_DAYS"]?.toLong() ?: 30,
            maxUploadBytes = (env["ORBITS_MAX_UPLOAD_MB"]?.toLong() ?: 100) * 1024 * 1024,
            trustProxy = env["ORBITS_TRUST_PROXY"].toBoolean(),
            demo = env["ORBITS_DEMO"].toBoolean(),
            search = env["ORBITS_SEARCH"]?.toBoolean() ?: true,
            appPolicy = env["ORBITS_APP_POLICY"]?.let { v -> Marketplace.Policy.entries.firstOrNull { it.name.equals(v, ignoreCase = true) }
                ?: error("ORBITS_APP_POLICY must be approved, verified or open") } ?: Marketplace.Policy.APPROVED,
            marketplaceUrl = env["ORBITS_MARKETPLACE_URL"] ?: "https://apps.orbits-chat.team/catalog.json",
            serverApps = env["ORBITS_SERVER_APPS"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() },
            sourceUrl = env["ORBITS_SOURCE_URL"]?.takeIf { it.isNotBlank() } ?: Settings().sourceUrl,
            pushDelaySeconds = env["ORBITS_PUSH_DELAY_SECONDS"]?.toLong() ?: 10,
            defaultLocale = env["ORBITS_DEFAULT_LOCALE"]?.let { I18n.supported(it) ?: error("ORBITS_DEFAULT_LOCALE must be one of ${I18n.SUPPORTED}") } ?: "en",
            webhookAllowPrivate = env["ORBITS_WEBHOOK_ALLOW_PRIVATE"].toBoolean(),
            trustedHosts = env["ORBITS_TRUSTED_HOSTS"].orEmpty().split(',').map { it.trim().lowercase().trimEnd('.') }.filter { it.isNotEmpty() }.toSet(),
            pushPreviews = env["ORBITS_PUSH_PREVIEWS"]?.toBoolean() ?: true,
            vapidSubject = env["ORBITS_VAPID_SUBJECT"] ?: "mailto:admin@localhost",
            publicUrl = (env["ORBITS_PUBLIC_URL"] ?: "http://localhost:$port").trimEnd('/'),
            mail = MailSettings.fromEnv(env),
            digestDelayMinutes = env["ORBITS_DIGEST_DELAY_MINUTES"]?.toLong() ?: 60,
            pushGateways = gateways,
            iosFcmApps = env["ORBITS_IOS_FCM_APPS"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
            llmEncryptionKey = llmEncryptionKey(env["ORBITS_LLM_ENCRYPTION_KEY"]),
            metricsToken = env["ORBITS_METRICS_TOKEN"]?.takeIf { it.isNotBlank() },
            reportChannel = env["ORBITS_REPORT_CHANNEL_ID"]?.toLong()?.also { require(it > 0 && !env["ORBITS_REPORT_BOT_TOKEN"].isNullOrBlank()) },
            reportBotToken = env["ORBITS_REPORT_BOT_TOKEN"],
            retentionBots = env["ORBITS_RETENTION_BOTS"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { it.toLong() }.toSet(),
            feedbackUrl = env["ORBITS_FEEDBACK_URL"]?.trim()?.takeIf { it.isNotEmpty() }?.also {
                require(it.startsWith("https://") || it.startsWith("http://")) { "ORBITS_FEEDBACK_URL must be an http(s) URL" }
            },
            feedbackToken = env["ORBITS_FEEDBACK_TOKEN"]?.trim()?.takeIf { it.isNotEmpty() },
            pwaLatestVersion = env["ORBITS_PWA_LATEST_VERSION"]?.trim()?.takeIf { it.isNotEmpty() },
            pwaReleaseToken = env["ORBITS_PWA_RELEASE_TOKEN"]?.trim()?.takeIf { it.isNotEmpty() },
        )
        Services(db, storage, settings).also { s ->
            // A restored backup must erase again what was deleted after it, before anyone can read it.
            kotlinx.coroutines.runBlocking { s.deletions.sync() }
        }
    } else null

    embeddedServer(Netty, port = port) { module(services, gateway, env["ORBITS_METRICS_TOKEN"]?.takeIf { it.isNotBlank() }) }.start(wait = true)
}

fun Application.module(services: Services?, gateway: PushGateway?, metricsToken: String? = services?.settings?.metricsToken) {
    install(MicrometerMetrics) { registry = Metrics.registry }
    if (services != null) orbits(services) else routing { get("/health") { call.respondHealth() } }
    if (gateway != null) routing { gatewayRoutes(gateway) }
    routing { metricsRoute(metricsToken, services?.outbox) }
}

data class Settings(
    val openSignup: Boolean = false,            // otherwise only the first account or an invite can sign up
    val openWorkspaceCreation: Boolean = false, // otherwise server:admin only
    val moderatorDeletion: ModeratorDeletion = ModeratorDeletion.WORKSPACE,
    val sessionIdleDays: Long = 30,             // a session unused this long stops working
    val maxUploadBytes: Long = 100L * 1024 * 1024,
    val trustProxy: Boolean = false,            // take the client IP from X-Forwarded-For; only behind a proxy you run
    val demo: Boolean = false,                  // serve the protocol demo page at /demo
    val search: Boolean = true,                 // message search (docs/search.md); off saves the indexing work
    val appPolicy: Marketplace.Policy = Marketplace.Policy.APPROVED, // who may install which app (docs/marketplace.md)
    val marketplaceUrl: String = "",            // the global app index; empty = none (env default: the public one)
    val serverApps: List<String> = emptyList(), // manifest URLs offered on this server at start
    // AGPL-3.0 section 13: people using this server over the network can get its source here. Running a modified
    // version? Point this at your modified source.
    val sourceUrl: String = "https://github.com/orbits-chat/orbits",
    val pushDelaySeconds: Long = 0,             // env default 10: message pushes wait, and are dropped if read meanwhile
    val defaultLocale: String = "en",           // mail and notifications for accounts without a language (docs/i18n.md)
    val pushPreviews: Boolean = true,           // previews in pushes for plain conversations; false = content-free everywhere
    val vapidSubject: String = "mailto:admin@localhost", // contact for push services (RFC 8292); use a real mailto: or https: URL
    val publicUrl: String = "http://localhost:8080", // how people reach this server; used in mailed links
    val mail: MailSettings? = null,             // null = no mail: emails stay unverified, admins reset passwords
    val digestDelayMinutes: Long = 60,          // unread DMs/mentions older than this go into the email digest (F1)
    val llmEncryptionKey: javax.crypto.SecretKey? = null, // wraps the optional server provider credential and summaries
    val metricsToken: String? = null,           // enables /metrics (Bearer)
    val pushGateways: Map<String, String> = emptyMap(), // allowed push gateways (url -> this server's key); the first is the default
    val webhookAllowPrivate: Boolean = false,   // allow outgoing requests to private/loopback addresses: bot webhooks, push endpoints, gateways on your own network
    val trustedHosts: Set<String> = emptySet(), // hosts reached even on a private address (split DNS), e.g. your own apps' host
    val iosFcmApps: Set<String> = emptySet(), // app IDs whose default gateway has been configured for iOS FCM
    val reportChannel: Long? = null,
    val retentionBots: Set<Long> = emptySet(),  // bot users that may erase the inquiries they opened (docs/configuration.md)
    val reportBotToken: String? = null,
    val feedbackUrl: String? = null,            // "Send feedback" goes here (Feedback.kt); null = off
    val feedbackToken: String? = null,          // sent to feedbackUrl as a Bearer token
    val pwaLatestVersion: String? = null,       // fallback until the first authenticated release webhook
    val pwaReleaseToken: String? = null,        // dedicated Bearer token; null disables webhook writes
) {
    val officialServer get() = publicUrl == "https://web.orbits-chat.team"

    init {
        require(pwaLatestVersion == null || stablePwaVersion.matches(pwaLatestVersion)) {
            "ORBITS_PWA_LATEST_VERSION must be a stable MAJOR.MINOR.PATCH version"
        }
    }
}

class Services(val db: Db, storage: Storage, val settings: Settings, dispatcher: PushDispatcher? = null, gateway: GatewayClient? = null) {
    val hub = Hub().also { Metrics.connections(it) }
    init { I18n.defaultLocale = settings.defaultLocale }
    val outbox = Outbox(db)
    val feedback = FeedbackService(db, outbox, settings)
    val pwaRelease = PwaRelease(db, settings)
    val webhooks = Webhooks(db, settings.webhookAllowPrivate, outbox, settings.trustedHosts)
    val vapid = loadVapid(db, settings.vapidSubject)
    private val gatewayClient = gateway ?: settings.pushGateways.takeIf { it.isNotEmpty() }?.let { HttpGatewayClient(it, it.keys.first()) }
    private val pushDelivery = PushDelivery(db, vapid, webhooks, gatewayClient)
    val notifier = Notifier(db, hub, outbox, settings.pushPreviews, settings.pushDelaySeconds * 1000)
    val mailer = Mailer(settings.mail, settings.publicUrl, outbox)

    init {
        val pushes = dispatcher ?: pushDelivery
        // Bound DB-heavy notification decisions separately from external delivery.
        val decisions = kotlinx.coroutines.sync.Semaphore(4)
        outbox.handle(Outbox.Kind.NOTIFY) { job, _ -> decisions.withPermit { notifier.runNotify(job) } }
        outbox.handle(Outbox.Kind.TRIGGER) { job, _ -> notifier.runTrigger(job) }
        outbox.handle(Outbox.Kind.PUSH) { job, _ -> notifier.runPush(job, pushes) { pushDelivery.forget(it) } }
        outbox.handle(Outbox.Kind.MAIL, mailer::run)
        outbox.handle(Outbox.Kind.WEBHOOK, webhooks::run)
        outbox.handle(Outbox.Kind.FEEDBACK) { job, last -> feedback.run(job, last) }
    }
    val mail = AccountMail(db, hub, mailer, settings.publicUrl, settings.digestDelayMinutes * 60_000)
    val userBlocks = UserBlocks(db, hub)
    val uploads = UploadService(db, storage, settings.maxUploadBytes)
    val linkPreviews = LinkPreviews(db)
    val bots = BotService(db, hub, webhooks)
    val marketplace = Marketplace(db, settings, webhooks)
    val search = Search(db, settings.search)
    val timeline = Timeline(db, hub, uploads, webhooks, notifier, search, settings.moderatorDeletion, settings.retentionBots, outbox)
    val conversations = Conversations(db, hub, timeline, uploads, notifier)
    val workspaces = WorkspaceService(db, hub, settings, notifier, uploads, mailer, conversations)
    val auth = Auth(db, settings, hub, notifier, mail, workspaces)
    val apps = AppService(db, hub, bots, webhooks, notifier, marketplace, conversations)
    val profiles = Profiles(db, hub, auth, uploads)
    val accounts = AccountService(db, hub, timeline, apps, uploads)
    val deletions = Deletions(db, storage, accounts, workspaces, conversations, timeline)
    val admin = AdminService(db, hub, accounts, apps)
    val reports = Reports(db, timeline, outbox, settings, auth)
    init { outbox.handle(Outbox.Kind.REPORT) { job, _ -> reports.notify(job.target, job.payload) } }
    val notifications = NotificationService(db, webhooks, settings.webhookAllowPrivate, vapid, settings.pushGateways.keys)
    val ephemeral = Ephemeral(db, hub)
    val agents = AgentService(db, hub, conversations)
    internal val serverModel = ServerModel(db, settings.llmEncryptionKey)
    val workspaceBriefs = WorkspaceBriefs(db, outbox, serverModel)
    init { WorkspaceChat(db, hub, outbox, timeline, serverModel, settings) }
    val streams = Streams(db, hub, timeline, conversations)
    val mls = Mls(db, hub)
    val gateway = Gateway(auth, conversations, timeline, ephemeral, streams, mls, hub, agents)
}

fun Application.orbits(s: Services) {
    install(WebSockets) {
        maxFrameSize = MAX_FRAME_BYTES
        pingPeriodMillis = 30_000
        timeoutMillis = 60_000
    }
    if (s.settings.trustProxy) install(XForwardedHeaders)
    s.outbox.start()
    launch { s.conversations.reads.run() }
    launch { s.marketplace.offerConfigured() } // ORBITS_SERVER_APPS
    monitor.subscribe(io.ktor.server.application.ApplicationStopping) { s.outbox.close() } // unfinished jobs run after restart
    routing {
        get("/health") { call.respondHealth() }
        get("/v1/pwa/version") {
            call.response.header("Cache-Control", "no-store")
            call.response.header("Vary", "Accept")
            val release = s.pwaRelease.latest()
            if (release == null) call.respond(HttpStatusCode.NoContent)
            else if (call.request.header("Accept")?.contains("application/json") == true) {
                call.respondText(JsonFormat.printer().print(release), ContentType.Application.Json)
            } else call.respondText(release.version, ContentType.Text.Plain)
        }
        if (s.settings.demo) staticResources("/demo", "demo") // protocol demo page, uses only the public API
        // Admin console: static files on the public API only. Strict CSP: no inline code, nothing from elsewhere, never framed.
        staticResources("/i18n", "i18n") // translation catalogs for the web pages (I18n.kt)
        get("/source") { call.respondRedirect(s.settings.sourceUrl) } // AGPL-3.0 section 13
        get("/admin") { call.respondRedirect("/admin/") } // the page loads its files relative to /admin/
        get("/developers") { call.respondRedirect("/admin/#/apps") }
        staticResources("/onboarding/workspace", "workspace-onboarding") {
            modify { _, call ->
                call.response.header("Cache-Control", "no-store")
                call.response.header("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; font-src 'self'; img-src 'self' data: blob:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
                call.response.header("X-Content-Type-Options", "nosniff")
                call.response.header("Referrer-Policy", "no-referrer")
            }
        }
        staticResources("/admin", "admin") {
            modify { _, call ->
                call.response.header("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'")
                call.response.header("X-Frame-Options", "DENY")
                call.response.header("Referrer-Policy", "no-referrer")
            }
        }
        get("/reset-password") {
            call.response.header("X-Frame-Options", "DENY")
            call.respondText(RESET_PAGE, ContentType.Text.Html)
        }
        get("/oauth/authorize") {
            // The consent screen must never be framed, or another site could trick an admin into approving (clickjacking).
            call.response.header("X-Frame-Options", "DENY")
            call.response.header("Content-Security-Policy", "frame-ancestors 'none'")
            call.respondText(CONSENT_PAGE, ContentType.Text.Html)
        }
        restRoutes(s)
        gatewayRoutes(s.gateway)
    }
    launch { s.search.run() }
    launch {
        val log = LoggerFactory.getLogger("workspace-agent")
        while (true) {
            delay(15.seconds)
            runCatching { s.workspaceBriefs.refresh() }.onFailure { log.warn("workspace recap refresh failed", it) }
        }
    }
    launch {
        val log = LoggerFactory.getLogger("deletions")
        while (true) {
            delay(10.seconds)
            runCatching { s.deletions.sync() }.onFailure { log.warn("copying the deletion log failed", it) }
        }
    }
    launch {
        while (true) {
            delay(30.seconds)
            s.streams.expireIdle()
        }
    }
    launch {
        val log = LoggerFactory.getLogger("digest")
        while (true) {
            delay(5.minutes)
            runCatching { s.mail.digest() }.onFailure { log.warn("digest failed", it) }
        }
    }
    launch {
        val log = LoggerFactory.getLogger("cleanup")
        while (true) {
            delay(1.hours)
            // Separately: one failure must not stop the others from meeting their retention periods.
            listOf<suspend () -> Any?>(s.auth::cleanup, s.mls::cleanup, s.apps::cleanup, s.notifications::cleanup, s.mail::cleanup, s.webhooks::cleanup, s.reports::cleanup, s.deletions::cleanup, s.workspaceBriefs::cleanup)
                .forEach { runCatching { it() }.onFailure { e -> log.warn("cleanup failed", e) } }
        }
    }
}

const val MAX_FRAME_BYTES = 256L * 1024

private val RESET_PAGE: String by lazy { Services::class.java.getResource("/pages/reset-password.html")!!.readText() }
private val CONSENT_PAGE: String by lazy { Services::class.java.getResource("/oauth/authorize.html")!!.readText() }

fun now(): Long = System.currentTimeMillis()
