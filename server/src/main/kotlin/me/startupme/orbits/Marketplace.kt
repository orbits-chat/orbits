package me.startupme.orbits

import com.google.protobuf.util.JsonFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.startupme.orbits.db.Tables.APPS
import me.startupme.orbits.db.Tables.APP_REGISTRATIONS
import me.startupme.orbits.db.Tables.INSTALLATIONS
import me.startupme.orbits.db.tables.records.AppsRecord
import me.startupme.orbits.proto.v1.AddManifestApp
import me.startupme.orbits.proto.v1.AppLevel
import me.startupme.orbits.proto.v1.AppManifest
import me.startupme.orbits.proto.v1.Catalog
import me.startupme.orbits.proto.v1.CatalogEntry
import me.startupme.orbits.proto.v1.RegisterApp
import me.startupme.orbits.proto.v1.RegisteredApp
import org.jooq.DSLContext
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.Duration
import java.util.Base64

/**
 * The app marketplace (docs/marketplace.md): manifests, apps registering themselves on this server, the global index,
 * and who may install what (ORBITS_APP_POLICY).
 */
class Marketplace(private val db: Db, private val settings: Settings, private val webhooks: Webhooks) {
    enum class Policy { APPROVED, VERIFIED, OPEN }

    /** One app of the global index; [manifest] is the snapshot the index reviewed. */
    data class Listed(val manifestUrl: String, val manifest: AppManifest, val verified: Boolean, val featured: Boolean)

    private val log = LoggerFactory.getLogger(Marketplace::class.java)
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build()
    private val json = JsonFormat.parser().ignoringUnknownFields()
    private val registrations = RateLimiter(max = 30, windowMillis = 3_600_000)
    private val policy = settings.appPolicy
    @Volatile private var index: Pair<Long, List<Listed>> = 0L to emptyList()

    // ---- manifests

    suspend fun fetchManifest(url: String): AppManifest = withContext(Dispatchers.IO) {
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri?.scheme != "https" && !(uri?.scheme == "http" && (settings.webhookAllowPrivate || webhooks.isTrusted(uri.host)))) throw invalid("manifest_url must be https")
        webhooks.validate(url) // SSRF guard: no private addresses unless the server allows them
        val response = runCatching {
            webhooks.guarded(url) {
                http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).header("Accept", "application/json").GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream())
            }
        }.getOrElse { throw invalid("could not fetch the manifest: ${it.message}") }
        if (response.statusCode() != 200) throw invalid("the manifest URL answered ${response.statusCode()}")
        val bytes = response.body().use { it.readNBytes(MAX_MANIFEST + 1) }
        if (bytes.size > MAX_MANIFEST) throw invalid("the manifest is larger than 64 KiB")
        val manifest = runCatching { AppManifest.newBuilder().also { json.merge(bytes.decodeToString(), it) }.build() }
            .getOrElse { throw invalid("the manifest is not valid JSON for AppManifest") }
        validate(url, manifest)
        manifest
    }

    /** The rules a manifest must follow, whoever serves it (docs/marketplace.md section 1). */
    fun validate(url: String, m: AppManifest) {
        if (m.manifestVersion != 1) throw invalid("manifest_version must be 1")
        if (!ID.matches(m.id)) throw invalid("id must be a reverse-DNS name such as com.example.app")
        if (m.name.trim().length !in 1..60) throw invalid("name must be 1 to 60 characters")
        if (m.description.length > 500) throw invalid("description is too long")
        if (m.redirectUrisCount !in 1..10 || !m.redirectUrisList.all(AppService::isValidRedirect)) throw invalid("1 to 10 valid redirect_uris")
        if (m.scopesCount == 0 || !Scopes.WORKSPACE.containsAll(m.scopesList)) throw invalid("scopes must be workspace scopes")
        val origin = origin(url)
        val own = m.redirectUrisList + listOfNotNull(m.installUrl.ifEmpty { null }, m.webhookUrl.ifEmpty { null })
        if (own.any { runCatching { origin(it) }.getOrNull() != origin }) throw invalid("install_url, redirect_uris and webhook_url must be on the manifest's origin $origin")
        if (m.settingsUrl.isNotEmpty()) {
            val page = runCatching { URI(m.settingsUrl) }.getOrNull()
            if (page == null || page.host == null || page.rawUserInfo != null || page.rawQuery != null || page.rawFragment != null ||
                origin(m.settingsUrl) != origin || m.settingsUrl.length > 2000) {
                throw invalid("settings_url must be on the manifest's origin without a query or fragment")
            }
        }
        if (m.registrationKey.isNotEmpty() && runCatching { Base64.getDecoder().decode(m.registrationKey) }.getOrNull()?.size != 32) {
            throw invalid("registration_key must be a base64 Ed25519 public key (32 bytes)")
        }
    }

    // ---- the global index (ORBITS_MARKETPLACE_URL)

    suspend fun index(): List<Listed> {
        val url = settings.marketplaceUrl.ifEmpty { return emptyList() }
        val (at, cached) = index
        if (now() - at < INDEX_TTL) return cached
        val fresh = runCatching {
            withContext(Dispatchers.IO) {
                val r = http.send(HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString())
                if (r.statusCode() != 200) error("HTTP ${r.statusCode()}")
                parseIndex(r.body())
            }
        }.onFailure { log.warn("could not read the marketplace index {}: {}", url, it.message) }.getOrNull()
        index = now() to (fresh ?: cached)
        return index.second
    }

    /** `{"apps": [{"manifest_url", "verified", "featured", "manifest": {...}}]}`; entries breaking the rules are skipped. */
    fun parseIndex(text: String): List<Listed> {
        val root = com.google.protobuf.Struct.newBuilder().also { json.merge(text, it) }.build()
        return root.fieldsMap["apps"]?.listValue?.valuesList.orEmpty().mapNotNull { v ->
            val f = v.structValue.fieldsMap
            runCatching {
                val url = f.getValue("manifest_url").stringValue
                val manifest = AppManifest.newBuilder().also { json.merge(JsonFormat.printer().print(f.getValue("manifest")), it) }.build()
                validate(url, manifest)
                Listed(url, manifest, f["verified"]?.boolValue == true, f["featured"]?.boolValue == true)
            }.onFailure { log.warn("marketplace index: skipping {}: {}", f["manifest_url"]?.stringValue, it.message) }.getOrNull()
        }
    }

    private suspend fun verifiedIds() = index().filter { it.verified }.map { it.manifest.id }.toSet()

    // ---- registration: the app registers itself (POST /oauth/register)

    suspend fun register(r: RegisterApp, ip: String): RegisteredApp {
        if (!registrations.hit(ip)) throw rateLimited()
        val m = fetchManifest(r.manifestUrl)
        val requestHash = verifySignature(r, m)
        val verified = verifiedIds()
        val secret = Tokens.new()
        val app = db.tx { dsl ->
            val known = dsl.selectFrom(APPS).where(APPS.MANIFEST_ID.eq(m.id)).fetchOne()
            val allowed = known != null || policy == Policy.OPEN || (policy == Policy.VERIFIED && m.id in verified)
            if (!allowed) throw forbidden("this server does not offer ${m.id}; a server admin can add it (Server > Apps)")
            val at = now()
            checkRegistrationTimestamp(r.timestamp, at)
            dsl.deleteFrom(APP_REGISTRATIONS).where(APP_REGISTRATIONS.EXPIRES_AT.lt(at)).execute()
            val accepted = dsl.insertInto(APP_REGISTRATIONS)
                .set(APP_REGISTRATIONS.REQUEST_HASH, requestHash)
                .set(APP_REGISTRATIONS.EXPIRES_AT, r.timestamp + REGISTRATION_WINDOW)
                .onConflictDoNothing().execute()
            if (accepted == 0) throw forbidden("this registration request was already used; sign a fresh timestamp")
            upsert(dsl, r.manifestUrl, m, known?.level?.toInt() ?: AppLevel.GLOBAL_VALUE, known?.workspaceId).apply {
                clientSecretHash = Tokens.hash(secret)
                store()
            }
        }
        log.info("app {} registered itself from {}", m.id, origin(r.manifestUrl))
        return RegisteredApp.newBuilder().setClientId(app.clientId).setClientSecret(secret).setAppId(app.id).build()
    }

    private fun checkRegistrationTimestamp(timestamp: Long, at: Long) {
        if (timestamp !in (at - REGISTRATION_WINDOW)..(at + REGISTRATION_WINDOW)) {
            throw invalid("timestamp must be within 5 minutes of the server's clock")
        }
    }

    private fun verifySignature(r: RegisterApp, m: AppManifest): String {
        if (m.registrationKey.isEmpty()) throw invalid("the manifest has no registration_key, so the app cannot register itself")
        checkRegistrationTimestamp(r.timestamp, now())
        val message = "orbits-app-registration\n${r.manifestUrl}\n${settings.publicUrl}\n${r.timestamp}"
        val ok = runCatching {
            val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(ED25519_X509_PREFIX + Base64.getDecoder().decode(m.registrationKey)))
            Signature.getInstance("Ed25519").run { initVerify(key); update(message.toByteArray()); verify(Base64.getDecoder().decode(r.signature)) }
        }.getOrDefault(false)
        if (!ok) throw forbidden("the signature does not match the manifest's registration_key")
        return Tokens.hash(message)
    }

    /** One row per manifest id; a later manifest updates it. The id stays bound to the origin that first used it. */
    private fun upsert(dsl: DSLContext, url: String, m: AppManifest, level: Int, workspaceId: Long?): AppsRecord {
        val row = dsl.selectFrom(APPS).where(APPS.MANIFEST_ID.eq(m.id)).fetchOne() ?: dsl.newRecord(APPS).apply {
            clientId = "app_" + Tokens.new().take(32)
            clientSecretHash = Tokens.hash(Tokens.new()) // unusable until the app registers itself
            createdAt = now()
            manifestId = m.id
        }
        if (row.manifestUrl != null && origin(row.manifestUrl) != origin(url)) throw invalid("${m.id} already belongs to ${origin(row.manifestUrl)}")
        row.manifestUrl = url
        row.manifest = JsonFormat.printer().preservingProtoFieldNames().omittingInsignificantWhitespace().print(m)
        row.name = m.name.trim()
        row.description = m.description
        row.redirectUris = m.redirectUrisList.joinToString("\n")
        row.scopes = m.scopesList.toSet().sorted().joinToString(" ")
        row.webhookUrl = m.webhookUrl.ifEmpty { null }
        if (row.webhookUrl != null && row.webhookSecret == null) row.webhookSecret = Tokens.new()
        if (row.webhookUrl == null) row.webhookSecret = null
        row.level = level.toShort()
        row.workspaceId = workspaceId
        row.store()
        return row
    }

    // ---- who may install what

    /** On the consent screen: may [userId] (an admin of [workspaceId]) install [app] there? */
    suspend fun checkInstallable(app: AppsRecord, workspaceId: Long, userId: Long) {
        val verified = if (app.level.toInt() == AppLevel.GLOBAL_VALUE) verifiedIds() else emptySet()
        db.tx { dsl -> if (!installable(dsl, app, workspaceId, userId, verified)) throw forbidden(NOT_OFFERED) }
    }

    private fun installable(dsl: DSLContext, app: AppsRecord, workspaceId: Long, userId: Long, verified: Set<String>) = when {
        policy == Policy.OPEN || isServerAdmin(dsl, userId) -> true
        else -> when (app.level.toInt()) {
            AppLevel.SERVER_VALUE -> true
            AppLevel.WORKSPACE_VALUE -> app.workspaceId == workspaceId
            AppLevel.GLOBAL_VALUE -> policy == Policy.VERIFIED && app.manifestId in verified
            else -> app.ownerId != null && isWorkspaceAdmin(dsl, workspaceId, app.ownerId) // the developer's own workspaces
        }
    }

    // ---- catalogs

    /** What can be installed in [workspaceId] and what is, for any member. */
    suspend fun workspaceCatalog(p: Principal, workspaceId: Long): Catalog {
        val listed = index()
        val verified = listed.filter { it.verified }.map { it.manifest.id }.toSet()
        return db.tx { dsl ->
            requireWorkspaceReader(dsl, workspaceId, p.userId)
            val admin = isWorkspaceAdmin(dsl, workspaceId, p.userId)
            val installed = dsl.select(INSTALLATIONS.APP_ID).from(INSTALLATIONS).where(INSTALLATIONS.WORKSPACE_ID.eq(workspaceId)).fetchSet(INSTALLATIONS.APP_ID)
            val rows = dsl.selectFrom(APPS).where(APPS.LEVEL.`in`(AppLevel.SERVER_VALUE.toShort(), AppLevel.WORKSPACE_VALUE.toShort(), AppLevel.GLOBAL_VALUE.toShort())
                .or(APPS.ID.`in`(installed)).or(APPS.OWNER_ID.eq(p.userId))).fetch()
                .filter { it.id in installed || it.level.toInt() != AppLevel.WORKSPACE_VALUE || it.workspaceId == workspaceId }
            val entries = rows.filter { it.suspendedAt == null || it.id in installed }.map { a ->
                entry(a, verified = a.manifestId in verified, featured = listed.any { it.manifest.id == a.manifestId && it.featured },
                    installed = a.id in installed, installable = a.suspendedAt == null && admin && installable(dsl, a, workspaceId, p.userId, verified),
                    workspaceId = workspaceId, showSettings = admin)
            }.filter { it.installed || it.installable || it.app.level == AppLevel.SERVER || it.app.level == AppLevel.WORKSPACE }
            // Global apps not registered here yet: installable when the policy lets them in.
            val known = rows.mapNotNull { it.manifestId }.toSet()
            val global = if (policy == Policy.APPROVED && !isServerAdmin(dsl, p.userId)) emptyList()
                else listed.filter { it.manifest.id !in known && (it.verified || policy == Policy.OPEN) }.map {
                    listedEntry(it, installable = admin, workspaceId = workspaceId)
                }
            Catalog.newBuilder().addAllEntries(entries + global).build()
        }
    }

    /** A workspace admin adds an app for this workspace only. */
    suspend fun addWorkspaceApp(p: Principal, workspaceId: Long, r: AddManifestApp): CatalogEntry {
        db.tx { dsl -> requireWorkspaceScope(dsl, workspaceId, p.userId, Scopes.WORKSPACE_ADMIN) }
        val m = fetchManifest(r.manifestUrl)
        return db.tx { dsl ->
            val known = dsl.selectFrom(APPS).where(APPS.MANIFEST_ID.eq(m.id)).fetchOne()
            val level = known?.level?.toInt()
            val app = when {
                level == AppLevel.SERVER_VALUE -> known // already offered on the whole server
                level == AppLevel.WORKSPACE_VALUE && known!!.workspaceId != workspaceId ->
                    throw invalid("${m.id} is another workspace's app; a server admin can offer it on the whole server")
                else -> upsert(dsl, r.manifestUrl, m, AppLevel.WORKSPACE_VALUE, workspaceId)
            }
            entry(app, installable = true, workspaceId = workspaceId)
        }
    }

    /** Server admins: the global index, marked with what this server offers, plus everything offered that is not in it. */
    suspend fun adminCatalog(p: Principal): Catalog {
        val listed = index()
        return db.tx { dsl ->
            requireServerAdmin(dsl, p.userId)
            val rows = dsl.selectFrom(APPS).where(APPS.MANIFEST_ID.isNotNull.or(APPS.LEVEL.eq(AppLevel.SERVER_VALUE.toShort()))).fetch()
            val byId = rows.filter { it.manifestId != null }.associateBy { it.manifestId }
            val fromIndex = listed.map { l ->
                val row = byId[l.manifest.id]
                listedEntry(l, installable = true, workspaceId = null).toBuilder().apply {
                    if (row != null) setApp(row.toProto()).setLevel(row.toProto().level)
                    offered = row?.level?.toInt() == AppLevel.SERVER_VALUE
                }.build()
            }
            val listedIds = listed.map { it.manifest.id }.toSet()
            val others = rows.filter { it.manifestId !in listedIds }.map { entry(it, installable = true, workspaceId = null) }
            Catalog.newBuilder().addAllEntries(fromIndex + others).build()
        }
    }

    /** Server admins offer an app on this server: a manifest (from the index or anywhere), or a hand-registered app. */
    suspend fun offer(p: Principal?, r: AddManifestApp): CatalogEntry {
        p?.let { db.tx { dsl -> requireServerAdmin(dsl, it.userId) } }
        if (r.appId > 0) return db.tx { dsl ->
            val app = dsl.selectFrom(APPS).where(APPS.ID.eq(r.appId)).fetchOne() ?: throw notFound("app not found")
            app.level = AppLevel.SERVER_VALUE.toShort(); app.workspaceId = null; app.store()
            entry(app, installable = true, workspaceId = null)
        }
        val m = fetchManifest(r.manifestUrl)
        return db.tx { dsl -> entry(upsert(dsl, r.manifestUrl, m, AppLevel.SERVER_VALUE, null), installable = true, workspaceId = null) }
    }

    /** No longer offered on the whole server. Installations stay; the app is back to what it was without the offer. */
    suspend fun withdraw(p: Principal, appId: Long) = db.tx { dsl ->
        requireServerAdmin(dsl, p.userId)
        val app = dsl.selectFrom(APPS).where(APPS.ID.eq(appId)).fetchOne() ?: throw notFound("app not found")
        if (app.level.toInt() == AppLevel.SERVER_VALUE) {
            app.level = (if (app.ownerId != null) AppLevel.DEVELOPER_VALUE else AppLevel.GLOBAL_VALUE).toShort()
            app.store()
        }
    }

    /** ORBITS_SERVER_APPS: offered at start by the operator's own configuration; retried until the apps are up. */
    suspend fun offerConfigured() {
        val pending = settings.serverApps.toMutableList()
        while (pending.isNotEmpty()) {
            for (url in pending.toList()) {
                runCatching { offer(null, AddManifestApp.newBuilder().setManifestUrl(url).build()) }
                    .onSuccess { pending.remove(url) }
                    .onFailure { log.info("ORBITS_SERVER_APPS: {} not ready yet ({})", url, it.message) }
            }
            if (pending.isNotEmpty()) kotlinx.coroutines.delay(60_000)
        }
    }

    private fun manifestOf(a: AppsRecord) = a.manifest?.let { text ->
        runCatching { AppManifest.newBuilder().also { json.merge(text, it) }.build() }.getOrNull()
    }

    internal fun settingsLink(a: AppsRecord, workspaceId: Long, code: String): String {
        val url = manifestOf(a)?.settingsUrl?.takeIf { it.isNotEmpty() } ?: throw notFound("app has no settings page")
        return AppService.withQuery(url, "server" to settings.publicUrl, "workspace_id" to workspaceId.toString(), "settings_code" to code)
    }

    private fun entry(a: AppsRecord, verified: Boolean = false, featured: Boolean = false, installed: Boolean = false,
                      installable: Boolean, workspaceId: Long?, showSettings: Boolean = false): CatalogEntry {
        val manifest = manifestOf(a)
        return CatalogEntry.newBuilder().setLevel(AppLevel.forNumber(a.level.toInt())).setApp(a.toProto())
            .setManifestUrl(a.manifestUrl ?: "").apply { manifest?.let { setManifest(it) } }
            .setVerified(verified).setFeatured(featured).setInstalled(installed).setInstallable(installable)
            .setOffered(a.level.toInt() == AppLevel.SERVER_VALUE)
            .setSettingsAvailable(showSettings && installed && a.suspendedAt == null && !manifest?.settingsUrl.isNullOrEmpty())
            .setInstallUrl(manifest?.let { installUrl(it, workspaceId) } ?: "").build()
    }

    private fun listedEntry(l: Listed, installable: Boolean, workspaceId: Long?) = CatalogEntry.newBuilder()
        .setLevel(AppLevel.GLOBAL).setManifestUrl(l.manifestUrl).setManifest(l.manifest)
        .setVerified(l.verified).setFeatured(l.featured).setInstallable(installable).setInstallUrl(installUrl(l.manifest, workspaceId)).build()

    private fun installUrl(m: AppManifest, workspaceId: Long?): String {
        if (m.installUrl.isEmpty()) return ""
        val q = "server=" + URLEncoder.encode(settings.publicUrl, Charsets.UTF_8) + (workspaceId?.let { "&workspace_id=$it" } ?: "")
        return m.installUrl + (if ('?' in m.installUrl) "&" else "?") + q
    }

    companion object {
        const val NOT_OFFERED = "this app is not offered here: a server admin can offer it (Server > Apps), or a workspace admin add it to the workspace"
        private const val MAX_MANIFEST = 64 * 1024
        private const val INDEX_TTL = 3_600_000L
        private const val REGISTRATION_WINDOW = 5 * 60_000L
        private val ID = Regex("[a-z0-9]+(\\.[a-z0-9-]+)+")
        // DER prefix that turns a raw 32-byte Ed25519 public key into an X.509 SubjectPublicKeyInfo.
        private val ED25519_X509_PREFIX = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)

        fun origin(url: String): String = URI(url).let { "${it.scheme}://${it.authority}" }
    }
}
