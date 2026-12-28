package me.startupme.orbits

import io.ktor.websocket.CloseReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.startupme.orbits.db.Tables.APPS
import me.startupme.orbits.db.Tables.APP_SETTINGS_CODES
import me.startupme.orbits.db.Tables.BOTS
import me.startupme.orbits.db.Tables.INSTALLATIONS
import me.startupme.orbits.db.Tables.OAUTH_CODES
import me.startupme.orbits.db.Tables.OAUTH_USED_CODES
import me.startupme.orbits.db.Tables.SESSIONS
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.Tables.WORKSPACE_GRANTS
import me.startupme.orbits.db.tables.records.AppsRecord
import me.startupme.orbits.db.tables.records.OauthCodesRecord
import me.startupme.orbits.proto.v1.App
import me.startupme.orbits.proto.v1.AppCreated
import me.startupme.orbits.proto.v1.Apps
import me.startupme.orbits.proto.v1.AppSettingsLink
import me.startupme.orbits.proto.v1.AppSettingsSession
import me.startupme.orbits.proto.v1.AuthorizeRequest
import me.startupme.orbits.proto.v1.AuthorizeResult
import me.startupme.orbits.proto.v1.AdminApp
import me.startupme.orbits.proto.v1.AdminApps
import me.startupme.orbits.proto.v1.CreateApp
import me.startupme.orbits.proto.v1.UpdateApp
import me.startupme.orbits.proto.v1.Installation
import me.startupme.orbits.proto.v1.Installations
import me.startupme.orbits.proto.v1.OAuthToken
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64

/** An RFC 6749 error from the token endpoint. */
class OAuthFailure(val error: String, val description: String, val status: Int = 400) : RuntimeException(description)

/** Third-party apps installed with OAuth 2.0 authorization code + optional PKCE (app.proto). */
class AppService(
    private val db: Db, private val hub: Hub, private val bots: BotService, private val webhooks: Webhooks, private val notifier: Notifier,
    private val marketplace: Marketplace, private val conversations: Conversations,
) {
    private val log = org.slf4j.LoggerFactory.getLogger(AppService::class.java)

    suspend fun create(p: Principal, r: CreateApp): AppCreated {
        val name = r.name.trim()
        if (name.length !in 1..60) throw invalid("name must be 1 to 60 characters")
        if (r.description.length > 500) throw invalid("description is too long")
        if (r.redirectUrisCount !in 1..10 || !r.redirectUrisList.all(::isValidRedirect)) {
            throw invalid("1 to 10 redirect_uris, each https (or http on localhost) without a fragment")
        }
        val scopes = r.scopesList.toSet()
        if (scopes.isEmpty() || !Scopes.WORKSPACE.containsAll(scopes)) throw invalid("scopes must be workspace scopes")
        val url = r.webhookUrl.trim().ifEmpty { null }
        if (url != null) withContext(Dispatchers.IO) { webhooks.validate(url) }
        val secret = Tokens.new()
        val webhookSecret = url?.let { Tokens.new() }
        val app = db.tx { dsl ->
            dsl.insertInto(APPS)
                .set(APPS.CLIENT_ID, "app_" + Tokens.new().take(32))
                .set(APPS.CLIENT_SECRET_HASH, Tokens.hash(secret))
                .set(APPS.OWNER_ID, p.userId)
                .set(APPS.NAME, name)
                .set(APPS.DESCRIPTION, r.description)
                .set(APPS.REDIRECT_URIS, r.redirectUrisList.joinToString("\n"))
                .set(APPS.SCOPES, scopes.sorted().joinToString(" "))
                .set(APPS.WEBHOOK_URL, url)
                .set(APPS.WEBHOOK_SECRET, webhookSecret)
                .set(APPS.CREATED_AT, now())
                .returning().fetchOne()!!
        }
        return AppCreated.newBuilder().setApp(app.toProto()).setClientSecret(secret).setWebhookSecret(webhookSecret ?: "").build()
    }

    suspend fun list(p: Principal): Apps = db.tx { dsl ->
        Apps.newBuilder().addAllApps(dsl.selectFrom(APPS).where(APPS.OWNER_ID.eq(p.userId)).orderBy(APPS.ID).fetch().map { it.toProto() }).build()
    }

    /** New client secret and webhook secret; installations keep working and sign webhooks with the new secret. */
    suspend fun rotateSecret(p: Principal, appId: Long): AppCreated {
        val secret = Tokens.new()
        val (app, botIds) = db.tx { dsl ->
            val app = owned(dsl, p, appId)
            app.clientSecretHash = Tokens.hash(secret)
            if (app.webhookUrl != null) app.webhookSecret = Tokens.new()
            app.store()
            val botIds = dsl.select(INSTALLATIONS.BOT_USER_ID).from(INSTALLATIONS).where(INSTALLATIONS.APP_ID.eq(appId)).fetch(INSTALLATIONS.BOT_USER_ID)
            dsl.update(BOTS).set(BOTS.WEBHOOK_SECRET, app.webhookSecret).where(BOTS.USER_ID.`in`(botIds)).execute()
            app to botIds
        }
        botIds.forEach { webhooks.set(it, app.webhookUrl, app.webhookSecret) }
        return AppCreated.newBuilder().setApp(app.toProto()).setClientSecret(secret).setWebhookSecret(app.webhookSecret ?: "").build()
    }

    /** Deletes the app and uninstalls it from every workspace. */
    suspend fun delete(p: Principal, appId: Long) = deleteAsOwner(p.userId, appId)

    /** Also used when the owner's account is deleted. */
    suspend fun deleteAsOwner(ownerId: Long, appId: Long) = deleteApp(appId, ownerId)

    /** [ownerId] null: anyone allowed to delete it (server admins; manifest apps have no owner). */
    private suspend fun deleteApp(appId: Long, ownerId: Long?) {
        val removed = db.tx { dsl ->
            dsl.selectFrom(APPS).where(APPS.ID.eq(appId), if (ownerId != null) APPS.OWNER_ID.eq(ownerId) else DSL.noCondition()).fetchOne() ?: throw notFound("app not found")
            val installs = dsl.selectFrom(INSTALLATIONS).where(INSTALLATIONS.APP_ID.eq(appId)).fetch()
            val audiences = installs.map { Triple(it.workspaceId, it.botUserId, workspaceAudience(dsl, it.workspaceId)) }
            installs.forEach { removeBot(dsl, it.workspaceId, it.botUserId) }
            dsl.deleteFrom(OAUTH_CODES).where(OAUTH_CODES.APP_ID.eq(appId)).execute()
            dsl.deleteFrom(APPS).where(APPS.ID.eq(appId)).execute()
            audiences
        }
        removed.forEach { (workspace, bot, audience) -> bots.afterRemoval(bot); announceLeft(hub, audience, workspace, bot) }
    }

    /** Unset fields stay. Installed bots follow name and webhook changes; their approved scopes stay as they were. */
    suspend fun update(p: Principal, appId: Long, r: UpdateApp): AppCreated {
        if (r.hasName() && r.name.trim().length !in 1..60) throw invalid("name must be 1 to 60 characters")
        if (r.hasDescription() && r.description.length > 500) throw invalid("description is too long")
        if (r.hasRedirectUris() && (r.redirectUris.urisCount !in 1..10 || !r.redirectUris.urisList.all(::isValidRedirect))) {
            throw invalid("1 to 10 redirect_uris, each https (or http on localhost) without a fragment")
        }
        if (r.hasScopes() && (r.scopes.scopesCount == 0 || !Scopes.WORKSPACE.containsAll(r.scopes.scopesList))) throw invalid("scopes must be workspace scopes")
        val url = if (r.hasWebhookUrl()) r.webhookUrl.trim().ifEmpty { null } else null
        if (url != null) withContext(Dispatchers.IO) { webhooks.validate(url) }
        var newSecret: String? = null
        val (app, bots) = db.tx { dsl ->
            val app = owned(dsl, p, appId)
            if (r.hasName()) app.name = r.name.trim()
            if (r.hasDescription()) app.description = r.description
            if (r.hasRedirectUris()) app.redirectUris = r.redirectUris.urisList.joinToString("\n")
            if (r.hasScopes()) app.scopes = r.scopes.scopesList.toSet().sorted().joinToString(" ")
            if (r.hasWebhookUrl()) {
                if (url != null && app.webhookSecret == null) newSecret = Tokens.new().also { app.webhookSecret = it }
                if (url == null) app.webhookSecret = null
                app.webhookUrl = url
            }
            app.store()
            val bots = dsl.select(INSTALLATIONS.BOT_USER_ID).from(INSTALLATIONS).where(INSTALLATIONS.APP_ID.eq(appId)).fetch(INSTALLATIONS.BOT_USER_ID)
            if (r.hasName()) dsl.update(USERS).set(USERS.DISPLAY_NAME, app.name).where(USERS.ID.`in`(bots)).execute()
            if (r.hasWebhookUrl()) dsl.update(BOTS).set(BOTS.WEBHOOK_URL, app.webhookUrl).set(BOTS.WEBHOOK_SECRET, app.webhookSecret).where(BOTS.USER_ID.`in`(bots)).execute()
            app to bots
        }
        if (r.hasWebhookUrl()) bots.forEach { webhooks.set(it, app.webhookUrl, app.webhookSecret) }
        return AppCreated.newBuilder().setApp(app.toProto()).setWebhookSecret(newSecret ?: "").build()
    }

    suspend fun webhookDeliveries(p: Principal, appId: Long, beforeId: Long, limit: Int) = webhooks.deliveries(
        db.tx { dsl -> owned(dsl, p, appId); dsl.select(INSTALLATIONS.BOT_USER_ID).from(INSTALLATIONS).where(INSTALLATIONS.APP_ID.eq(appId)).fetch(INSTALLATIONS.BOT_USER_ID) },
        beforeId, limit)

    /** What the consent screen shows (nothing for a suspended app). Public, but only for a registered redirect_uri, so it cannot be used to phish. */
    suspend fun publicInfo(clientId: String, redirectUri: String): App = db.tx { dsl ->
        val app = byClientId(dsl, clientId) ?: throw notFound("unknown client_id")
        if (redirectUri !in app.redirects()) throw invalid("redirect_uri is not registered for this app")
        app.toProto().toBuilder().clearWebhookUrl().build()
    }

    /** The admin approved on the consent screen: issue a single-use code bound to everything that was shown. */
    suspend fun authorize(p: Principal, r: AuthorizeRequest): AuthorizeResult {
        if (r.state.length > 500) throw invalid("state is too long")
        if (r.codeChallenge.isNotEmpty() && (r.codeChallengeMethod != "S256" || !PKCE.matches(r.codeChallenge))) {
            throw invalid("code_challenge must be a S256 challenge")
        }
        val code = Tokens.new()
        db.tx { dsl ->
            val app = byClientId(dsl, r.clientId) ?: throw notFound("unknown client_id")
            if (r.redirectUri !in app.redirects()) throw invalid("redirect_uri is not registered for this app")
            val scopes = r.scopesList.toSet().ifEmpty { app.scopeSet() }
            if (!app.scopeSet().containsAll(scopes)) throw invalid("the app did not register some of these scopes")
            requireWorkspaceScope(dsl, r.workspaceId, p.userId, Scopes.WORKSPACE_ADMIN)
            app
        }.let { marketplace.checkInstallable(it, r.workspaceId, p.userId) } // ORBITS_APP_POLICY (docs/marketplace.md)
        db.tx { dsl ->
            val app = byClientId(dsl, r.clientId) ?: throw notFound("unknown client_id")
            val scopes = r.scopesList.toSet().ifEmpty { app.scopeSet() }
            val channel = r.initialChannelId.takeUnless { it == 0L }
            channel?.let { conversations.initialAppChannel(dsl, r.workspaceId, it, p.userId) }
            dsl.insertInto(OAUTH_CODES)
                .set(OAUTH_CODES.CODE_HASH, Tokens.hash(code))
                .set(OAUTH_CODES.APP_ID, app.id)
                .set(OAUTH_CODES.WORKSPACE_ID, r.workspaceId)
                .set(OAUTH_CODES.USER_ID, p.userId)
                .set(OAUTH_CODES.INITIAL_CHANNEL_ID, channel)
                .set(OAUTH_CODES.APPROVER_DEVICE_ID, p.deviceId.takeIf { channel != null })
                .set(OAUTH_CODES.REDIRECT_URI, r.redirectUri)
                .set(OAUTH_CODES.SCOPES, scopes.sorted().joinToString(" "))
                .set(OAUTH_CODES.CODE_CHALLENGE, r.codeChallenge.ifEmpty { null })
                .set(OAUTH_CODES.EXPIRES_AT, now() + CODE_TTL)
                .execute()
        }
        return AuthorizeResult.newBuilder().setRedirectUrl(withQuery(r.redirectUri, "code" to code, "state" to r.state)).build()
    }

    /** POST /oauth/token, authorization_code grant. Installs (or reinstalls) the app and returns its bot token. */
    suspend fun token(form: Map<String, String>, basic: Pair<String, String>?): OAuthToken {
        if (form["grant_type"] != "authorization_code") throw OAuthFailure("unsupported_grant_type", "only authorization_code is supported")
        val (clientId, secret) = basic ?: ((form["client_id"] ?: "") to (form["client_secret"] ?: ""))
        val code = form["code"] ?: throw OAuthFailure("invalid_request", "code is required")
        val app = db.tx { dsl -> byClientId(dsl, clientId) }
        if (app == null || !MessageDigest.isEqual(app.clientSecretHash.toByteArray(), Tokens.hash(secret).toByteArray())) {
            throw OAuthFailure("invalid_client", "client authentication failed", 401)
        }
        // Single use: the code is burned in its own transaction, so a failed check below still consumes it.
        val codeHash = Tokens.hash(code)
        val grant = db.tx { dsl -> dsl.deleteFrom(OAUTH_CODES).where(OAUTH_CODES.CODE_HASH.eq(codeHash)).returning().fetchOne() }
        if (grant == null) {
            revokeReplayed(codeHash)
            throw OAuthFailure("invalid_grant", "code is invalid or expired")
        }
        if (grant.appId != app.id || grant.expiresAt < now()) throw OAuthFailure("invalid_grant", "code is invalid or expired")
        if (form["redirect_uri"] != grant.redirectUri) throw OAuthFailure("invalid_grant", "redirect_uri does not match")
        grant.codeChallenge?.let { challenge ->
            val verifier = form["code_verifier"] ?: throw OAuthFailure("invalid_grant", "code_verifier is required")
            if (!PKCE.matches(verifier) || !MessageDigest.isEqual(s256(verifier).toByteArray(), challenge.toByteArray())) {
                throw OAuthFailure("invalid_grant", "code_verifier does not match")
            }
        }
        var replaced: Long? = null
        val result = db.tx { dsl ->
            val channel = grant.initialChannelId?.let { id ->
                try {
                    requireWorkspaceScope(dsl, grant.workspaceId, grant.userId, Scopes.WORKSPACE_ADMIN)
                    conversations.initialAppChannel(dsl, grant.workspaceId, id, grant.userId, lock = true)
                } catch (_: ApiError) {
                    throw OAuthFailure("invalid_grant", "the approved channel is no longer available; approve the install again")
                }
            }
            install(dsl, app, grant) { replaced = it }.also {
                if (channel != null) {
                    try { conversations.joinInTransaction(dsl, channel, grant.userId, grant.approverDeviceId!!, it.botUserId) }
                    catch (e: ApiError) { throw OAuthFailure("invalid_grant", e.message) }
                }
                if (replaced == null) notifier.queueAppInstalled(dsl, grant.workspaceId, app.name)
                dsl.insertInto(OAUTH_USED_CODES).set(OAUTH_USED_CODES.CODE_HASH, codeHash)
                    .set(OAUTH_USED_CODES.TOKEN_HASH, Tokens.hash(it.accessToken)).set(OAUTH_USED_CODES.USED_AT, now()).execute()
            }
        }
        if (replaced != null) hub.kick(replaced!!, REINSTALLED) { true }
        else announceJoined(db, hub, grant.workspaceId, result.botUserId)
        webhooks.set(result.botUserId, app.webhookUrl, app.webhookSecret)
        return result
    }

    suspend fun installations(p: Principal, workspaceId: Long): Installations = db.tx { dsl ->
        requireWorkspaceReader(dsl, workspaceId, p.userId)
        installationsWhere(dsl, INSTALLATIONS.WORKSPACE_ID.eq(workspaceId))
    }

    suspend fun settingsLink(p: Principal, workspaceId: Long, appId: Long): AppSettingsLink = db.tx { dsl ->
        if (p.user.isBot) throw forbidden("only a person can open app settings")
        requireWorkspaceScope(dsl, workspaceId, p.userId, Scopes.WORKSPACE_ADMIN)
        val install = dsl.selectFrom(INSTALLATIONS).where(INSTALLATIONS.APP_ID.eq(appId), INSTALLATIONS.WORKSPACE_ID.eq(workspaceId)).fetchOne()
            ?: throw notFound("app is not installed here")
        val app = dsl.selectFrom(APPS).where(APPS.ID.eq(appId), APPS.SUSPENDED_AT.isNull).fetchOne()
            ?: throw notFound("app is unavailable")
        val code = Tokens.new()
        val url = marketplace.settingsLink(app, workspaceId, code)
        dsl.insertInto(APP_SETTINGS_CODES).set(APP_SETTINGS_CODES.CODE_HASH, Tokens.hash(code))
            .set(APP_SETTINGS_CODES.BOT_USER_ID, install.botUserId).set(APP_SETTINGS_CODES.USER_ID, p.userId)
            .set(APP_SETTINGS_CODES.EXPIRES_AT, now() + 60_000L).execute()
        AppSettingsLink.newBuilder().setUrl(url).build()
    }

    suspend fun redeemSettings(p: Principal, code: String): AppSettingsSession = db.tx { dsl ->
        val install = dsl.selectFrom(INSTALLATIONS).where(INSTALLATIONS.BOT_USER_ID.eq(p.userId)).fetchOne()
            ?: throw forbidden("an app installation must redeem the settings code")
        val grant = dsl.deleteFrom(APP_SETTINGS_CODES).where(APP_SETTINGS_CODES.CODE_HASH.eq(Tokens.hash(code)),
            APP_SETTINGS_CODES.BOT_USER_ID.eq(p.userId), APP_SETTINGS_CODES.EXPIRES_AT.gt(now())).returning().fetchOne()
            ?: throw notFound("settings link has expired or was already used")
        requireWorkspaceScope(dsl, install.workspaceId, grant.userId, Scopes.WORKSPACE_ADMIN)
        AppSettingsSession.newBuilder().setWorkspaceId(install.workspaceId).setUserId(grant.userId).build()
    }

    /** Where the caller's app is installed. */
    suspend fun appInstallations(p: Principal, appId: Long): Installations = db.tx { dsl ->
        owned(dsl, p, appId)
        installationsWhere(dsl, INSTALLATIONS.APP_ID.eq(appId))
    }

    suspend fun testWebhook(p: Principal, appId: Long) = db.tx { dsl -> owned(dsl, p, appId) }.let { app ->
        val url = app.webhookUrl ?: throw invalid("the app has no webhook_url")
        webhooks.test(url, app.webhookSecret!!)
    }

    private fun installationsWhere(dsl: DSLContext, condition: org.jooq.Condition): Installations {
        val rows = dsl.select(INSTALLATIONS.asterisk(), APPS.asterisk(), USERS.asterisk()).from(INSTALLATIONS)
            .join(APPS).on(APPS.ID.eq(INSTALLATIONS.APP_ID))
            .join(USERS).on(USERS.ID.eq(INSTALLATIONS.BOT_USER_ID))
            .where(condition).orderBy(INSTALLATIONS.CREATED_AT).fetch()
        val bots = rows.map { it[INSTALLATIONS.BOT_USER_ID] }
        val grants = dsl.select(WORKSPACE_GRANTS.USER_ID, WORKSPACE_GRANTS.SCOPE).from(WORKSPACE_GRANTS)
            .where(WORKSPACE_GRANTS.USER_ID.`in`(bots)).fetchGroups(WORKSPACE_GRANTS.USER_ID, WORKSPACE_GRANTS.SCOPE)
        return Installations.newBuilder().addAllInstallations(rows.map {
            val install = it.into(INSTALLATIONS)
            Installation.newBuilder()
                .setApp(it.into(APPS).toProto().toBuilder().clearWebhookUrl())
                .setWorkspaceId(install.workspaceId)
                .setBot(it.into(USERS).toProto())
                .addAllScopes(grants[install.botUserId].orEmpty().sorted())
                .setInstalledBy(install.installedBy)
                .setCreatedAt(install.createdAt)
                .build()
        }).build()
    }

    suspend fun uninstall(p: Principal, workspaceId: Long, appId: Long) {
        var audience: List<Long> = emptyList()
        val botId = db.tx { dsl ->
            requireWorkspaceScope(dsl, workspaceId, p.userId, Scopes.WORKSPACE_ADMIN)
            val install = dsl.selectFrom(INSTALLATIONS).where(INSTALLATIONS.APP_ID.eq(appId), INSTALLATIONS.WORKSPACE_ID.eq(workspaceId)).fetchOne()
                ?: throw notFound("app is not installed here")
            audience = workspaceAudience(dsl, workspaceId)
            removeBot(dsl, workspaceId, install.botUserId)
            install.botUserId
        }
        bots.afterRemoval(botId)
        announceLeft(hub, audience, workspaceId, botId)
    }

    /** Periodic: drop authorization codes nobody exchanged. */
    suspend fun cleanup() = db.tx { dsl ->
        dsl.deleteFrom(OAUTH_CODES).where(OAUTH_CODES.EXPIRES_AT.lt(now())).execute()
        dsl.deleteFrom(OAUTH_USED_CODES).where(OAUTH_USED_CODES.USED_AT.lt(now() - 24 * 3600_000L)).execute()
        dsl.deleteFrom(APP_SETTINGS_CODES).where(APP_SETTINGS_CODES.EXPIRES_AT.lt(now())).execute()
    }

    /** A code that was already exchanged came back: whoever has it may also have its token, so that token goes. */
    private suspend fun revokeReplayed(codeHash: String) {
        val bot = db.tx { dsl ->
            val used = dsl.deleteFrom(OAUTH_USED_CODES).where(OAUTH_USED_CODES.CODE_HASH.eq(codeHash)).returning().fetchOne() ?: return@tx null
            dsl.deleteFrom(SESSIONS).where(SESSIONS.TOKEN_HASH.eq(used.tokenHash)).returning(SESSIONS.USER_ID).fetchOne()?.userId
        } ?: return
        log.warn("an exchanged OAuth code was replayed; revoked the token it issued (bot {})", bot)
        hub.kick(bot, REPLAYED) { true }
    }

    /** First install creates the bot; a reinstall keeps it, replaces its scopes and token. */
    private fun install(dsl: DSLContext, app: AppsRecord, grant: OauthCodesRecord, onReplaced: (Long) -> Unit): OAuthToken {
        val scopes = grant.scopes.split(' ').filter { it.isNotEmpty() }.toSet()
        val existing = dsl.selectFrom(INSTALLATIONS).where(INSTALLATIONS.APP_ID.eq(app.id), INSTALLATIONS.WORKSPACE_ID.eq(grant.workspaceId)).fetchOne()
        val (botId, token) = if (existing != null) {
            dsl.deleteFrom(SESSIONS).where(SESSIONS.USER_ID.eq(existing.botUserId)).execute()
            dsl.deleteFrom(WORKSPACE_GRANTS).where(WORKSPACE_GRANTS.WORKSPACE_ID.eq(grant.workspaceId), WORKSPACE_GRANTS.USER_ID.eq(existing.botUserId)).execute()
            grantWorkspaceScopes(dsl, grant.workspaceId, existing.botUserId, scopes)
            onReplaced(existing.botUserId)
            existing.botUserId to issueSession(dsl, existing.botUserId, "app").second
        } else {
            val (user, _, token) = createBotUser(dsl, grant.workspaceId, botHandle(app.name), app.name, scopes, grant.userId, app.webhookUrl, app.webhookSecret)
            dsl.insertInto(INSTALLATIONS)
                .set(INSTALLATIONS.APP_ID, app.id)
                .set(INSTALLATIONS.WORKSPACE_ID, grant.workspaceId)
                .set(INSTALLATIONS.BOT_USER_ID, user.id)
                .set(INSTALLATIONS.INSTALLED_BY, grant.userId)
                .set(INSTALLATIONS.CREATED_AT, now())
                .execute()
            user.id to token
        }
        return OAuthToken.newBuilder()
            .setAccessToken(token).setTokenType("bearer").setScope(scopes.sorted().joinToString(" "))
            .setWorkspaceId(grant.workspaceId).setBotUserId(botId).setInstallerUserId(grant.userId).setAppId(app.id)
            .setInitialChannelId(grant.initialChannelId ?: 0L).build()
    }

    private fun owned(dsl: DSLContext, p: Principal, appId: Long): AppsRecord =
        dsl.selectFrom(APPS).where(APPS.ID.eq(appId), APPS.OWNER_ID.eq(p.userId)).fetchOne() ?: throw notFound("app not found")

    /** Suspended apps are invisible to the install flow. */
    private fun byClientId(dsl: DSLContext, clientId: String) = dsl.selectFrom(APPS).where(APPS.CLIENT_ID.eq(clientId), APPS.SUSPENDED_AT.isNull).fetchOne()

    /** Server admin (admin.proto). */
    suspend fun setSuspended(appId: Long, suspended: Boolean) {
        val bots = db.tx { dsl ->
            val updated = dsl.update(APPS).set(APPS.SUSPENDED_AT, if (suspended) now() else null).where(APPS.ID.eq(appId)).execute()
            if (updated == 0) throw notFound("app not found")
            if (suspended) dsl.deleteFrom(OAUTH_CODES).where(OAUTH_CODES.APP_ID.eq(appId)).execute()
            dsl.select(BOTS.USER_ID, BOTS.WEBHOOK_URL, BOTS.WEBHOOK_SECRET).from(BOTS).join(INSTALLATIONS).on(INSTALLATIONS.BOT_USER_ID.eq(BOTS.USER_ID))
                .where(INSTALLATIONS.APP_ID.eq(appId)).fetch()
        }
        for (b in bots) {
            if (suspended) {
                webhooks.set(b.value1(), null, null)
                hub.kick(b.value1(), SUSPENDED) { true }
            } else webhooks.set(b.value1(), b.value2(), b.value3())
        }
    }

    suspend fun adminList(query: String, afterId: Long, limit: Int): AdminApps = db.tx { dsl ->
        val n = if (limit <= 0) 100 else minOf(limit, 500)
        val q = query.trim().lowercase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val match = if (q.isEmpty()) DSL.noCondition() else DSL.or(APPS.NAME.lower().like("$q%", '\\'), APPS.CLIENT_ID.eq(query.trim()))
        val rows = dsl.selectFrom(APPS).where(APPS.ID.gt(afterId), match).orderBy(APPS.ID).limit(n + 1).fetch()
        val page = rows.take(n)
        val owners = dsl.selectFrom(USERS).where(USERS.ID.`in`(page.map { it.ownerId })).fetchMap(USERS.ID)
        val installs = dsl.select(INSTALLATIONS.APP_ID, DSL.count()).from(INSTALLATIONS).where(INSTALLATIONS.APP_ID.`in`(page.map { it.id }))
            .groupBy(INSTALLATIONS.APP_ID).fetchMap(INSTALLATIONS.APP_ID, DSL.count())
        AdminApps.newBuilder().addAllApps(page.map { a ->
            AdminApp.newBuilder().setApp(a.toProto()).apply { owners[a.ownerId]?.let { setOwner(it.toProto()) } }.setInstallationCount(installs[a.id] ?: 0)
                .setSuspendedAt(a.suspendedAt ?: 0).build()
        }).setNextAfterId(if (rows.size > n) page.last().id else 0).build()
    }

    suspend fun adminDelete(appId: Long) = deleteApp(appId, null)

    private fun AppsRecord.redirects() = redirectUris.split('\n')
    private fun AppsRecord.scopeSet() = scopes.split(' ').filter { it.isNotEmpty() }.toSet()

    companion object {
        private const val CODE_TTL = 10 * 60_000L
        private val PKCE = Regex("[A-Za-z0-9._~-]{43,128}")
        private val REINSTALLED = CloseReason(CloseReason.Codes.VIOLATED_POLICY, "app reinstalled")
    private val SUSPENDED = CloseReason(CloseReason.Codes.VIOLATED_POLICY, "app suspended")
    private val REPLAYED = CloseReason(CloseReason.Codes.VIOLATED_POLICY, "token revoked: its authorization code was replayed")

        fun s256(verifier: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

        fun isValidRedirect(uri: String): Boolean {
            val u = runCatching { URI(uri) }.getOrNull() ?: return false
            if (u.fragment != null || u.host.isNullOrEmpty() || uri.length > 2000) return false
            return u.scheme == "https" || (u.scheme == "http" && u.host in setOf("localhost", "127.0.0.1", "[::1]"))
        }

        fun withQuery(uri: String, vararg params: Pair<String, String>): String {
            val query = params.filter { it.second.isNotEmpty() }
                .joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, Charsets.UTF_8) }
            return uri + (if ('?' in uri) "&" else "?") + query
        }

        /** A unique, valid handle from the app name, e.g. "notion-sync-3fa2c1". */
        fun botHandle(name: String): String {
            val slug = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(20).ifEmpty { "app" }
            return "$slug-" + Tokens.hash(Tokens.new()).take(6)
        }
    }
}

fun AppsRecord.toProto(): App = App.newBuilder()
    .setId(id).setClientId(clientId).setName(name).setDescription(description)
    .addAllRedirectUris(redirectUris.split('\n')).addAllScopes(scopes.split(' ').filter { it.isNotEmpty() }.sorted())
    .setWebhookUrl(webhookUrl ?: "").setOwnerId(ownerId ?: 0).setCreatedAt(createdAt)
    .setLevel(me.startupme.orbits.proto.v1.AppLevel.forNumber(level.toInt()) ?: me.startupme.orbits.proto.v1.AppLevel.DEVELOPER)
    .setManifestUrl(manifestUrl ?: "").setWorkspaceId(workspaceId ?: 0)
    .setIconUrl(manifest?.let { Regex("\"icon_url\":\"([^\"]*)\"").find(it)?.groupValues?.get(1) } ?: "")
    .build()
