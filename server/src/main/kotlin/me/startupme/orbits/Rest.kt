package me.startupme.orbits

import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.Message
import com.google.protobuf.StringValue
import com.google.protobuf.util.JsonFormat
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.contentType
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import java.net.URLDecoder
import java.util.Base64
import me.startupme.orbits.db.Tables.SERVER_POLICY
import me.startupme.orbits.proto.v1.AuthorizeRequest
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.ChangePassword
import me.startupme.orbits.proto.v1.CreateApp
import me.startupme.orbits.proto.v1.PasswordResetConfirm
import me.startupme.orbits.proto.v1.PasswordResetRequest
import me.startupme.orbits.proto.v1.PwaReleaseAnnouncement
import me.startupme.orbits.proto.v1.PushRegistration
import me.startupme.orbits.proto.v1.AddManifestApp
import me.startupme.orbits.proto.v1.DeleteAccount
import me.startupme.orbits.proto.v1.RegisterApp
import me.startupme.orbits.proto.v1.DeleteWorkspace
import me.startupme.orbits.proto.v1.SendFeedback
import me.startupme.orbits.proto.v1.SetSuspension
import me.startupme.orbits.proto.v1.ServerPolicy
import me.startupme.orbits.proto.v1.UpdateApp
import me.startupme.orbits.proto.v1.UpdateMe
import me.startupme.orbits.proto.v1.SetDefaultChannels
import me.startupme.orbits.proto.v1.UpdateWorkspace
import me.startupme.orbits.proto.v1.UpdateNotificationSettings
import me.startupme.orbits.proto.v1.UpdateProfile
import me.startupme.orbits.proto.v1.OAuthError
import me.startupme.orbits.proto.v1.RedeemAppSettings
import me.startupme.orbits.proto.v1.CreateBot
import me.startupme.orbits.proto.v1.CreateInvite
import me.startupme.orbits.proto.v1.CreateUpload
import me.startupme.orbits.proto.v1.CreateWorkspace
import me.startupme.orbits.proto.v1.Error
import me.startupme.orbits.proto.v1.LinkPreviewRequest
import me.startupme.orbits.proto.v1.LoginRequest
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.SetPassword
import me.startupme.orbits.proto.v1.SetScopes
import me.startupme.orbits.proto.v1.SignupRequest

/** REST API; the endpoint list with required scopes is documented in proto/orbits/v1/auth.proto. */
fun Route.restRoutes(s: Services) {
    val auth = s.auth
    val ws = s.workspaces
    val ok = Ok.getDefaultInstance()

    post("/v1/webhooks/pwa-release") {
        call.rpc(PwaReleaseAnnouncement.newBuilder()) {
            s.pwaRelease.announce(call.request.header(HttpHeaders.Authorization), it.build())
            ok
        }
    }

    get("/v1/server-notice") { call.rpc { StringValue.of(s.db.tx { dsl ->
        dsl.select(SERVER_POLICY.NOTICE_URL).from(SERVER_POLICY).fetchSingle().value1()
            ?: if (s.settings.publicUrl == "https://web.orbits-chat.team") "https://orbits-chat.team/legal/ko/" else ""
    }) } }
    put("/v1/admin/server-notice") { call.rpc(StringValue.newBuilder()) { body ->
        val principal = call.principal(auth)
        s.db.tx { dsl ->
            requireServerAdmin(dsl, principal.userId)
            val url = body.value.trim()
            if (url.isNotEmpty()) {
                val uri = runCatching { java.net.URI(url) }.getOrNull()
                if (url.length > 2048 || uri?.scheme != "https" || uri.host.isNullOrEmpty() || uri.rawUserInfo != null || uri.port > 65535)
                    throw invalid("Expected an HTTPS notice URL without credentials")
            }
            dsl.update(SERVER_POLICY).set(SERVER_POLICY.NOTICE_URL, url).execute()
            StringValue.of(url)
        }
    } }
    // origin.remoteHost is the socket peer, or X-Forwarded-For when ORBITS_TRUST_PROXY is set.
    get("/v1/auth/policy") { call.rpc { s.db.tx { ServerPolicy.newBuilder().setPublicServer(isPublicServer(it)).build() } } }
    get("/v1/auth/web-signup") { call.rpc { s.db.tx { ServerPolicy.newBuilder().setPublicServer(isPublicServer(it)).build() } } }
    post("/v1/auth/signup") {
        call.rpc(SignupRequest.newBuilder()) {
            if (it.locale.isEmpty()) I18n.fromAcceptLanguage(call.request.headers[HttpHeaders.AcceptLanguage])?.let(it::setLocale)
            auth.signup(it.build(), call.request.origin.remoteHost)
        }
    }
    post("/v1/auth/login") { call.rpc(LoginRequest.newBuilder()) { auth.login(it.build(), call.request.origin.remoteHost) } }
    post("/v1/auth/logout") { call.rpc { val p = call.principal(auth); auth.revokeDevice(p, p.deviceId); ok } }

    get("/v1/me") { call.rpc { auth.me(call.principal(auth)) } }
    get("/v1/me/blocks") { call.rpc { s.userBlocks.list(call.principal(auth)) } }
    put("/v1/me/blocks/{id}") { call.rpc { s.userBlocks.update(call.principal(auth), call.id("id"), block = true) } }
    delete("/v1/me/blocks/{id}") { call.rpc { s.userBlocks.update(call.principal(auth), call.id("id"), block = false) } }
    put("/v1/me") { call.rpc(UpdateMe.newBuilder()) { s.profiles.updateMe(call.principal(auth), it.build()) } }
    post("/v1/me/email/verification") { call.rpc { s.mail.resendVerification(call.principal(auth)); ok } }
    post("/v1/feedback") { call.rpc(SendFeedback.newBuilder()) { s.feedback.send(call.principal(auth), it.build()); ok } }
    get("/v1/auth/verify-email") {
        val ok = s.mail.verify(call.request.queryParameters["token"].orEmpty())
        val locale = I18n.fromAcceptLanguage(call.request.headers[HttpHeaders.AcceptLanguage]) ?: I18n.defaultLocale
        call.respondText("<!doctype html><html lang=\"$locale\"><meta charset=utf-8><title>orbits</title><body style=\"font:16px system-ui;margin:80px auto;max-width:480px\"><h2>" +
            I18n.t(locale, if (ok) "Your email is verified." else "This link is invalid or expired.") + "</h2>", ContentType.Text.Html, if (ok) HttpStatusCode.OK else HttpStatusCode.BadRequest)
    }
    post("/v1/auth/password-reset") { call.rpc(PasswordResetRequest.newBuilder()) { s.mail.requestReset(it.build(), call.request.origin.remoteHost); ok } }
    post("/v1/auth/password-reset/confirm") { call.rpc(PasswordResetConfirm.newBuilder()) { s.mail.confirmReset(it.build()); ok } }
    delete("/v1/me") { call.rpc(DeleteAccount.newBuilder()) { s.accounts.deleteSelf(call.principal(auth), it.build()); ok } }
    put("/v1/me/password") { call.rpc(ChangePassword.newBuilder()) { auth.changePassword(call.principal(auth), it.build()); ok } }
    get("/v1/users/by-handle/{handle}") { call.rpc { s.profiles.user(call.principal(auth), null, call.parameters["handle"]) } }
    get("/v1/users/{id}") { call.rpc { s.profiles.user(call.principal(auth), call.id("id"), null) } }
    get("/v1/devices") { call.rpc { auth.devices(call.principal(auth)) } }
    get("/v1/push/vapid-public-key") { call.rpc { s.notifications.vapidKey() } }
    get("/v1/push/ios-fcm") { call.rpc {
        call.principal(auth)
        val id = call.request.queryParameters["app_id"]
        if (id == null || s.settings.pushGateways.isEmpty() || id !in s.settings.iosFcmApps) throw notFound("iOS FCM is not enabled for this app")
        ok
    } }
    put("/v1/devices/current/push") { call.rpc(PushRegistration.newBuilder()) { s.notifications.register(call.principal(auth), it.build()); ok } }
    delete("/v1/devices/current/push") { call.rpc { s.notifications.unregister(call.principal(auth)); ok } }
    get("/v1/notification-settings") { call.rpc { s.notifications.settings(call.principal(auth)) } }
    get("/v1/notifications/badge") { call.rpc { s.notifications.badge(call.principal(auth)) } }
    put("/v1/notification-settings") { call.rpc(UpdateNotificationSettings.newBuilder()) { s.notifications.update(call.principal(auth), it.build()) } }
    delete("/v1/devices/{id}") { call.rpc { auth.revokeDevice(call.principal(auth), call.id("id")); ok } }
    put("/v1/users/{id}/password") {
        call.rpc(SetPassword.newBuilder()) { auth.setPassword(call.principal(auth), call.id("id"), it.build()); ok }
    }
    put("/v1/users/{id}/scopes") {
        call.rpc(SetScopes.newBuilder()) { auth.setServerScopes(call.principal(auth), call.id("id"), it.build()); ok }
    }

    post("/v1/link-preview") { call.rpc(LinkPreviewRequest.newBuilder()) { s.linkPreviews.get(call.principal(auth), it.build()) } }
    post("/v1/workspaces") { call.rpc(CreateWorkspace.newBuilder()) { ws.create(call.principal(auth), it.build()) } }
    post("/v1/workspace-onboarding/grant") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.rpc {
            val principal = call.principal(auth)
            StringValue.of(ws.issueOnboardingGrant(principal, Tokens.hash(call.bearer())))
        }
    }
    post("/v1/workspace-onboarding/email-status") { call.rpc { com.google.protobuf.BoolValue.of(ws.verifyOnboardingEmail(auth, call.bearer(), null)) } }
    post("/v1/workspace-onboarding/email-send") { call.rpc { com.google.protobuf.BoolValue.of(ws.verifyOnboardingEmail(auth, call.bearer(), "")) } }
    post("/v1/workspace-onboarding/email-confirm") {
        call.rpc(StringValue.newBuilder()) {
            if (it.value.isEmpty()) throw invalid("expected six digits")
            com.google.protobuf.BoolValue.of(ws.verifyOnboardingEmail(auth, call.bearer(), it.value))
        }
    }
    post("/v1/workspace-onboarding/complete") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.rpc(CreateWorkspace.newBuilder()) { ws.createFromOnboarding(auth, call.bearer(), it.build()) }
    }
    get("/v1/workspaces") { call.rpc { ws.list(call.principal(auth)) } }
    get("/v1/search") {
        val q = call.request.queryParameters
        fun long(name: String) = q[name]?.toLongOrNull() ?: 0
        call.rpc {
            s.search.search(call.principal(auth), Search.Query(q["query"].orEmpty(), long("workspace_id"), long("conversation_id"), long("sender_id"),
                long("after"), long("before"), q["cursor"].orEmpty(), q["limit"]?.toIntOrNull() ?: 0))
        }
    }
    get("/v1/workspaces/discover") { call.rpc {
        val p = call.principal(auth)
        val q = call.request.queryParameters
        ws.discover(p, q["query"].orEmpty(), q["after_id"]?.toLongOrNull()?.coerceAtLeast(0) ?: 0L)
    } }
    get("/v1/workspaces/{id}/default-channels") { call.rpc { s.conversations.defaultChannels(call.principal(auth), call.id("id")) } }
    put("/v1/workspaces/{id}/default-channels") {
        call.rpc(SetDefaultChannels.newBuilder()) { s.conversations.defaultChannels(call.principal(auth), call.id("id"), it.channelIdsList.toSet()) }
    }
    post("/v1/workspaces/{id}/join") { call.rpc { ws.joinListed(call.principal(auth), call.id("id")) } }
    get("/v1/workspaces/{id}") { call.rpc { ws.get(call.principal(auth), call.id("id")) } }
    put("/v1/workspaces/{id}") { call.rpc(UpdateWorkspace.newBuilder()) { ws.update(call.principal(auth), call.id("id"), it.build()) } }
    delete("/v1/workspaces/{id}") { call.rpc(DeleteWorkspace.newBuilder()) { ws.delete(call.principal(auth), call.id("id"), it.build()); ok } }
    get("/v1/workspaces/{id}/invites") { call.rpc { ws.invites(call.principal(auth), call.id("id")) } }
    delete("/v1/workspaces/{id}/invites/{iid}") { call.rpc { ws.revokeInvite(call.principal(auth), call.id("id"), call.parameters["iid"]!!); ok } }
    post("/v1/workspaces/{id}/invites") {
        call.rpc(CreateInvite.newBuilder()) { ws.createInvite(call.principal(auth), call.id("id"), it.build()) }
    }
    post("/v1/invites/{code}/accept") { call.rpc { ws.accept(call.principal(auth), call.parameters["code"]!!) } }
    get("/v1/workspaces/{id}/members") {
        val q = call.request.queryParameters
        call.rpc {
            s.profiles.members(call.principal(auth), call.id("id"), q["query"].orEmpty(), q["limit"]?.toIntOrNull() ?: 0, q["after_id"]?.toLongOrNull() ?: 0)
        }
    }
    get("/v1/workspaces/{id}/members/{uid}") { call.rpc { s.profiles.member(call.principal(auth), call.id("id"), call.id("uid")) } }
    put("/v1/workspaces/{id}/profile") { call.rpc(UpdateProfile.newBuilder()) { s.profiles.updateProfile(call.principal(auth), call.id("id"), it.build()) } }
    delete("/v1/workspaces/{id}/members/{uid}") {
        call.rpc { ws.removeMember(call.principal(auth), call.id("id"), call.id("uid")); ok }
    }
    put("/v1/workspaces/{id}/members/{uid}/scopes") {
        call.rpc(SetScopes.newBuilder()) { ws.setScopes(call.principal(auth), call.id("id"), call.id("uid"), it.build()); ok }
    }

    post("/v1/workspaces/{id}/bots") { call.rpc(CreateBot.newBuilder()) { s.bots.create(call.principal(auth), call.id("id"), it.build()) } }
    get("/v1/workspaces/{id}/bots") {
        val q = call.request.queryParameters
        call.rpc { s.bots.list(call.principal(auth), call.id("id"), q["after_id"]?.toLongOrNull() ?: 0, q["limit"]?.toIntOrNull() ?: 0) }
    }
    get("/v1/workspaces/{id}/bots/{uid}/webhook-deliveries") {
        val q = call.request.queryParameters
        call.rpc { s.bots.webhookDeliveries(call.principal(auth), call.id("id"), call.id("uid"), q["before_id"]?.toLongOrNull() ?: 0, q["limit"]?.toIntOrNull() ?: 0) }
    }
    post("/v1/workspaces/{id}/bots/{uid}/token") { call.rpc { s.bots.rotate(call.principal(auth), call.id("id"), call.id("uid")) } }
    delete("/v1/workspaces/{id}/bots/{uid}") { call.rpc { s.bots.delete(call.principal(auth), call.id("id"), call.id("uid")); ok } }
    val apps = s.apps
    post("/v1/apps") { call.rpc(CreateApp.newBuilder()) { apps.create(call.principal(auth), it.build()) } }
    get("/v1/apps") { call.rpc { apps.list(call.principal(auth)) } }
    put("/v1/apps/{id}") { call.rpc(UpdateApp.newBuilder()) { apps.update(call.principal(auth), call.id("id"), it.build()) } }
    get("/v1/apps/{id}/webhook-deliveries") {
        val q = call.request.queryParameters
        call.rpc { apps.webhookDeliveries(call.principal(auth), call.id("id"), q["before_id"]?.toLongOrNull() ?: 0, q["limit"]?.toIntOrNull() ?: 0) }
    }
    get("/v1/apps/{id}/installations") { call.rpc { apps.appInstallations(call.principal(auth), call.id("id")) } }
    post("/v1/apps/{id}/webhook-test") { call.rpc { apps.testWebhook(call.principal(auth), call.id("id")) } }
    post("/v1/apps/{id}/secret") { call.rpc { apps.rotateSecret(call.principal(auth), call.id("id")) } }
    delete("/v1/apps/{id}") { call.rpc { apps.delete(call.principal(auth), call.id("id")); ok } }
    get("/v1/oauth/app") {
        call.rpc { apps.publicInfo(call.request.queryParameters["client_id"].orEmpty(), call.request.queryParameters["redirect_uri"].orEmpty()) }
    }
    post("/v1/oauth/authorize") { call.rpc(AuthorizeRequest.newBuilder()) { apps.authorize(call.principal(auth), it.build()) } }
    get("/v1/workspaces/{id}/apps") { call.rpc { apps.installations(call.principal(auth), call.id("id")) } }
    delete("/v1/workspaces/{id}/apps/{app}") { call.rpc { apps.uninstall(call.principal(auth), call.id("id"), call.id("app")); ok } }
    post("/v1/workspaces/{id}/apps/{app}/settings") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.rpc { apps.settingsLink(call.principal(auth), call.id("id"), call.id("app")) }
    }
    post("/v1/apps/settings/redeem") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.rpc(RedeemAppSettings.newBuilder()) { apps.redeemSettings(call.principal(auth), it.code) }
    }
    post("/oauth/token") { call.oauthToken(apps) }
    // Marketplace (app.proto, docs/marketplace.md)
    post("/oauth/register") { call.rpc(RegisterApp.newBuilder()) { s.marketplace.register(it.build(), call.request.origin.remoteHost) } }
    get("/v1/workspaces/{id}/catalog") { call.rpc { s.marketplace.workspaceCatalog(call.principal(auth), call.id("id")) } }
    post("/v1/workspaces/{id}/catalog") { call.rpc(AddManifestApp.newBuilder()) { s.marketplace.addWorkspaceApp(call.principal(auth), call.id("id"), it.build()) } }
    get("/v1/admin/marketplace") { call.rpc { s.marketplace.adminCatalog(call.principal(auth)) } }
    post("/v1/admin/catalog") { call.rpc(AddManifestApp.newBuilder()) { s.marketplace.offer(call.principal(auth), it.build()) } }
    delete("/v1/admin/catalog/{id}") { call.rpc { s.marketplace.withdraw(call.principal(auth), call.id("id")); ok } }

    get("/v1/admin/users") {
        val q = call.request.queryParameters
        call.rpc { s.admin.users(call.principal(auth), q["query"].orEmpty(), q["after_id"]?.toLongOrNull() ?: 0, q["limit"]?.toIntOrNull() ?: 0) }
    }
    put("/v1/admin/users/{id}/suspension") { call.rpc(SetSuspension.newBuilder()) { s.admin.setSuspension(call.principal(auth), call.id("id"), it.build()) } }
    delete("/v1/admin/users/{id}") { call.rpc { s.admin.deleteUser(call.principal(auth), call.id("id")); ok } }
    get("/v1/admin/workspaces") {
        val q = call.request.queryParameters
        call.rpc { s.admin.workspaces(call.principal(auth), q["after_id"]?.toLongOrNull() ?: 0, q["limit"]?.toIntOrNull() ?: 0) }
    }
    get("/v1/admin/stats") { call.rpc { s.admin.stats(call.principal(auth)) } }
    get("/v1/admin/server-policy") { call.rpc { s.userBlocks.policy(call.principal(auth)) } }
    put("/v1/admin/server-policy") { call.rpc(ServerPolicy.newBuilder()) { s.userBlocks.policy(call.principal(auth), it.build()) } }
    get("/v1/admin/apps") {
        val q = call.request.queryParameters
        call.rpc { s.admin.apps(call.principal(auth), q["query"].orEmpty(), q["after_id"]?.toLongOrNull() ?: 0, q["limit"]?.toIntOrNull() ?: 0) }
    }
    put("/v1/admin/apps/{id}/suspension") { call.rpc(SetSuspension.newBuilder()) { s.admin.setAppSuspension(call.principal(auth), call.id("id"), it.build()) } }
    delete("/v1/admin/apps/{id}") { call.rpc { s.admin.deleteApp(call.principal(auth), call.id("id")); ok } }

    post("/v1/rpc") { call.rpc(ClientFrame.newBuilder()) { s.gateway.handleHttp(call.principal(auth), it.build()) } }

    post("/v1/uploads") { call.rpc(CreateUpload.newBuilder()) { s.uploads.create(call.principal(auth), it.build()) } }
    get("/v1/uploads/{id}") { call.rpc { s.uploads.url(call.principal(auth), call.id("id")) } }
}

/** RFC 6749 token endpoint: form body in, snake_case JSON out, never cached. */
private suspend fun ApplicationCall.oauthToken(apps: AppService) {
    val printer = JsonFormat.printer().preservingProtoFieldNames().omittingInsignificantWhitespace()
    response.header(HttpHeaders.CacheControl, "no-store")
    try {
        val form = receiveParameters().entries().associate { it.key to it.value.first() }
        val basic = request.header(HttpHeaders.Authorization)?.takeIf { it.startsWith("Basic ") }?.let {
            val decoded = runCatching { Base64.getDecoder().decode(it.removePrefix("Basic ").trim()).decodeToString() }.getOrNull()
            val parts = decoded?.split(':', limit = 2)
            if (parts?.size != 2) throw OAuthFailure("invalid_client", "malformed Basic credentials", 401)
            URLDecoder.decode(parts[0], Charsets.UTF_8) to URLDecoder.decode(parts[1], Charsets.UTF_8)
        }
        respondText(printer.print(apps.token(form, basic)), ContentType.Application.Json)
    } catch (e: OAuthFailure) {
        respondText(printer.print(OAuthError.newBuilder().setError(e.error).setErrorDescription(e.description).build()),
            ContentType.Application.Json, HttpStatusCode.fromValue(e.status))
    }
}

private fun ApplicationCall.bearer(): String = request.header(HttpHeaders.Authorization)
    ?.takeIf { it.startsWith("Bearer ") }?.removePrefix("Bearer ")?.trim()?.takeIf { it.length == 43 }
    ?: throw unauthenticated("missing or invalid token")

private val PROTOBUF = ContentType("application", "x-protobuf")
private const val MAX_BODY_BYTES = 64L * 1024

private suspend fun ApplicationCall.principal(auth: Auth): Principal {
    val token = request.header(HttpHeaders.Authorization)?.removePrefix("Bearer ")?.trim()
    val p = token?.takeIf { it.isNotEmpty() }?.let { auth.authenticate(it) } ?: throw unauthenticated("missing or invalid token")
    auth.limits.rest(p.userId)
    return p
}

private fun ApplicationCall.id(name: String): Long = parameters[name]?.toLongOrNull() ?: throw invalid("bad $name")

private suspend fun ApplicationCall.rpc(handler: suspend () -> Message) = rpc(Ok.newBuilder()) { handler() }

/**
 * Bodies are the protocol's own messages, as protobuf or canonical JSON (D3).
 * The response is JSON if the request body or Accept header is JSON, protobuf otherwise.
 */
private suspend fun <B : Message.Builder> ApplicationCall.rpc(builder: B, handler: suspend (B) -> Message) {
    val json = request.contentType().match(ContentType.Application.Json) ||
        request.header(HttpHeaders.Accept)?.contains("application/json") == true
    val (status, body) = try {
        val bytes = receiveChannel().readRemaining(MAX_BODY_BYTES + 1).readByteArray()
        if (bytes.size > MAX_BODY_BYTES) throw invalid("body is too large")
        if (bytes.isNotEmpty()) {
            if (json) JsonFormat.parser().ignoringUnknownFields().merge(bytes.decodeToString(), builder) else builder.mergeFrom(bytes)
        }
        HttpStatusCode.OK to handler(builder)
    } catch (e: InvalidProtocolBufferException) {
        HttpStatusCode.BadRequest to invalid("malformed body").toProto()
    } catch (e: ApiError) {
        e.httpStatus() to e.toProto()
    }
    if (json) respondText(JsonFormat.printer().print(body), ContentType.Application.Json, status)
    else respondBytes(body.toByteArray(), PROTOBUF, status)
}

private fun ApiError.httpStatus() = when (code) {
    Error.Code.UNAUTHENTICATED -> HttpStatusCode.Unauthorized
    Error.Code.FORBIDDEN -> HttpStatusCode.Forbidden
    Error.Code.NOT_FOUND -> HttpStatusCode.NotFound
    Error.Code.INVALID -> HttpStatusCode.BadRequest
    Error.Code.RATE_LIMITED -> HttpStatusCode.TooManyRequests
    Error.Code.EPOCH_CONFLICT -> HttpStatusCode.Conflict
    else -> HttpStatusCode.InternalServerError
}
