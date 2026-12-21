package me.startupme.orbits

import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import me.startupme.orbits.proto.v1.App
import me.startupme.orbits.proto.v1.AppCreated
import me.startupme.orbits.proto.v1.AuthorizeRequest
import me.startupme.orbits.proto.v1.AuthorizeResult
import me.startupme.orbits.proto.v1.Bots
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateApp
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.CreateWorkspace
import me.startupme.orbits.proto.v1.GetHistory
import me.startupme.orbits.proto.v1.ListConversations
import me.startupme.orbits.proto.v1.Membership
import me.startupme.orbits.proto.v1.RemoveMember
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.UpdateConversation
import me.startupme.orbits.proto.v1.Workspace
import me.startupme.orbits.proto.v1.Installations
import me.startupme.orbits.proto.v1.OAuthError
import me.startupme.orbits.proto.v1.OAuthToken
import me.startupme.orbits.proto.v1.Ok
import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OAuthTest {
    private val redirect = "https://app.example.com/callback"
    private val verifier = "v".repeat(50)

    private suspend fun ApplicationTestBuilder.register(token: String, scopes: List<String> = listOf(Scopes.CHANNELS_CREATE)) =
        rest(HttpMethod.Post, "/v1/apps", token, CreateApp.newBuilder().setName("Notion Sync").setDescription("syncs pages")
            .addRedirectUris(redirect).addAllScopes(scopes).build()).parse(AppCreated.newBuilder()).build()

    private fun authorizeRequest(app: AppCreated, workspaceId: Long, pkce: Boolean = true) = AuthorizeRequest.newBuilder()
        .setClientId(app.app.clientId).setRedirectUri(redirect).setWorkspaceId(workspaceId).setState("xyz")
        .apply { if (pkce) setCodeChallenge(AppService.s256(verifier)).setCodeChallengeMethod("S256") }.build()

    /** Approves as [token] and returns the code from the redirect URL. */
    private suspend fun ApplicationTestBuilder.approve(token: String, req: AuthorizeRequest): String {
        val url = rest(HttpMethod.Post, "/v1/oauth/authorize", token, req).parse(AuthorizeResult.newBuilder()).redirectUrl
        assertTrue(url.startsWith("$redirect?"))
        val query = URI(url).rawQuery.split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }
        assertEquals("xyz", query["state"])
        return query.getValue("code")
    }

    private suspend fun ApplicationTestBuilder.exchange(app: AppCreated, code: String, secret: String = app.clientSecret,
                                                         codeVerifier: String? = verifier, redirectUri: String = redirect): HttpResponse =
        client.submitForm("/oauth/token", parameters {
            append("grant_type", "authorization_code")
            append("code", code)
            append("redirect_uri", redirectUri)
            append("client_id", app.app.clientId)
            append("client_secret", secret)
            if (codeVerifier != null) append("code_verifier", codeVerifier)
        })

    private suspend fun HttpResponse.token(): OAuthToken {
        assertEquals(200, status.value, bodyAsText())
        assertEquals("no-store", headers["Cache-Control"])
        return OAuthToken.newBuilder().also { jsonParser.merge(bodyAsText(), it) }.build()
    }

    private suspend fun HttpResponse.oauthError(): String {
        val body = bodyAsText()
        assertTrue(status.value in 400..401, body)
        return OAuthError.newBuilder().also { jsonParser.merge(body, it) }.error
    }

    @Test
    fun `apps must register safe redirect uris and real scopes`() = orbitsTest {
        val t = team("admin")
        fun app(uri: String, scope: String) = CreateApp.newBuilder().setName("x").addRedirectUris(uri).addScopes(scope).build()
        assertEquals(400, rest(HttpMethod.Post, "/v1/apps", t["admin"].token, app("http://evil.example.com/cb", Scopes.CHANNELS_CREATE)).status.value)
        assertEquals(400, rest(HttpMethod.Post, "/v1/apps", t["admin"].token, app("https://ok.example.com/cb#frag", Scopes.CHANNELS_CREATE)).status.value)
        assertEquals(400, rest(HttpMethod.Post, "/v1/apps", t["admin"].token, app("https://ok.example.com/cb", Scopes.SERVER_ADMIN)).status.value)
        rest(HttpMethod.Post, "/v1/apps", t["admin"].token, app("http://localhost:3000/cb", Scopes.CHANNELS_CREATE)).parse(AppCreated.newBuilder())
    }

    @Test
    fun `install with PKCE gives a workspace-scoped bot token, once`() = orbitsTest {
        val t = team("admin", "bob")
        val dev = t["bob"] // any account can register an app; only an admin can install it
        val app = register(dev.token)
        val info = rest(HttpMethod.Get, "/v1/oauth/app?client_id=${app.app.clientId}&redirect_uri=$redirect").parse(App.newBuilder())
        assertEquals("Notion Sync", info.name)
        assertEquals("", info.webhookUrl) // public info only

        val code = approve(t["admin"].token, authorizeRequest(app, t.workspace.id))
        assertEquals("invalid_grant", exchange(app, code, codeVerifier = "w".repeat(50)).oauthError())
        // the failed attempt used up the code
        assertEquals("invalid_grant", exchange(app, code).oauthError())

        val code2 = approve(t["admin"].token, authorizeRequest(app, t.workspace.id))
        assertEquals("invalid_client", exchange(app, code2, secret = "wrong").oauthError())
        val code3 = approve(t["admin"].token, authorizeRequest(app, t.workspace.id))
        assertEquals("invalid_grant", exchange(app, code3, redirectUri = "https://app.example.com/other").oauthError())

        val code4 = approve(t["admin"].token, authorizeRequest(app, t.workspace.id))
        val token = exchange(app, code4).token()
        assertEquals("bearer", token.tokenType)
        assertEquals(Scopes.CHANNELS_CREATE, token.scope)
        assertEquals(t.workspace.id, token.workspaceId)
        assertEquals(t["admin"].user.id, token.installerUserId)
        // the token is a bot in that workspace
        val (b, ready) = connect(token.accessToken)
        assertTrue(ready.ready.user.isBot)
        assertEquals("Notion Sync", ready.ready.user.displayName)
        assertTrue(b.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder()
            .setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.CHANNEL).setName("notion"))).hasConversations())

        // a replayed code is refused, and the token it issued is revoked (RFC 6749 4.1.2)
        assertEquals("invalid_grant", exchange(app, code4).oauthError())
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", token.accessToken).status.value)

        val installs = rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/apps", t["bob"].token).parse(Installations.newBuilder())
        assertEquals(listOf(app.app.id), installs.installationsList.map { it.app.id })
        val listedBots = rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/bots", t["admin"].token).parse(Bots.newBuilder())
        assertEquals(app.app.id, listedBots.botsList.single().appId)
    }

    @Test
    fun `only admins approve, only registered redirects and scopes`() = orbitsTest {
        val t = team("admin", "bob")
        val app = register(t["admin"].token)
        assertEquals(403, rest(HttpMethod.Post, "/v1/oauth/authorize", t["bob"].token, authorizeRequest(app, t.workspace.id)).status.value)
        assertEquals(400, rest(HttpMethod.Post, "/v1/oauth/authorize", t["admin"].token,
            authorizeRequest(app, t.workspace.id).toBuilder().setRedirectUri("https://evil.example.com/cb").build()).status.value)
        assertEquals(400, rest(HttpMethod.Post, "/v1/oauth/authorize", t["admin"].token,
            authorizeRequest(app, t.workspace.id).toBuilder().addScopes(Scopes.WORKSPACE_ADMIN).build()).status.value)
        assertEquals(400, client.get("/v1/oauth/app?client_id=${app.app.clientId}&redirect_uri=https://evil.example.com/cb").status.value)
        assertEquals(400, rest(HttpMethod.Post, "/v1/oauth/authorize", t["admin"].token,
            authorizeRequest(app, t.workspace.id, pkce = false).toBuilder().setCodeChallenge("short").setCodeChallengeMethod("plain").build()).status.value)

        // without PKCE, HTTP Basic client auth
        val code = approve(t["admin"].token, authorizeRequest(app, t.workspace.id, pkce = false))
        val basic = Base64.getEncoder().encodeToString("${app.app.clientId}:${app.clientSecret}".toByteArray())
        client.submitForm("/oauth/token", parameters {
            append("grant_type", "authorization_code"); append("code", code); append("redirect_uri", redirect)
        }) { header("Authorization", "Basic $basic") }.token()
    }

    private suspend fun ApplicationTestBuilder.rpc(token: String, req: ClientFrame.Builder): ServerFrame =
        rest(HttpMethod.Post, "/v1/rpc", token, req.setReqId(1).build()).parse(ServerFrame.newBuilder()).build()

    private suspend fun ApplicationTestBuilder.channel(token: String, ws: Long, name: String, encrypted: Boolean = false): Long =
        rpc(token, ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(ws)
            .setKind(Conversation.Kind.CHANNEL).setName(name).setE2Ee(encrypted))).conversations.conversationsList.single().id

    @Test
    fun `the approved channel is joined at install and a reinstall does not join twice`() = orbitsTest {
        val t = team("alice")
        val alice = t["alice"]
        val ws = t.workspace.id
        val app = register(alice.token)
        val general = channel(alice.token, ws, "general")
        channel(alice.token, ws, "other")
        val req = authorizeRequest(app, ws).toBuilder().setInitialChannelId(general).build()
        val first = exchange(app, approve(alice.token, req)).token()
        val again = exchange(app, approve(alice.token, req)).token()
        assertEquals(general, again.initialChannelId)
        assertEquals(first.botUserId, again.botUserId)
        val convs = rpc(again.accessToken, ClientFrame.newBuilder().setListConversations(ListConversations.newBuilder().setWorkspaceId(ws)))
        assertEquals(listOf(general), convs.conversations.conversationsList.map { it.id })
        val history = rpc(again.accessToken, ClientFrame.newBuilder().setGetHistory(GetHistory.newBuilder().setConversationId(general)))
        val event = history.events.eventsList.single()
        assertEquals(Membership.Change.JOINED, event.membership.change)
        assertEquals(first.botUserId, event.membership.userId)
        assertEquals(alice.user.id, event.membership.actorId)
    }

    @Test
    fun `only a joined plaintext channel in the approved workspace can be picked and it is rechecked on exchange`() = orbitsTest {
        val t = team("alice", "bob")
        val alice = t["alice"]
        val ws = t.workspace.id
        val app = register(alice.token)
        val other = rest(HttpMethod.Post, "/v1/workspaces", alice.token, CreateWorkspace.newBuilder().setName("other").build())
            .parse(Workspace.newBuilder()).id
        val outside = channel(alice.token, other, "outside")
        val encrypted = channel(alice.token, ws, "secret", encrypted = true)
        val left = channel(alice.token, ws, "left")
        assertTrue(rpc(alice.token, ClientFrame.newBuilder().setRemoveMember(RemoveMember.newBuilder()
            .setConversationId(left).setUserId(alice.user.id))).hasOk())
        val dm = rpc(alice.token, ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(ws)
            .setKind(Conversation.Kind.DM).addMemberIds(t["bob"].user.id))).conversations.conversationsList.single().id
        val archived = channel(alice.token, ws, "archive-me")
        fun req(id: Long) = authorizeRequest(app, ws).toBuilder().setInitialChannelId(id).build()
        for (id in listOf(outside, encrypted, left, dm)) {
            assertEquals(400, rest(HttpMethod.Post, "/v1/oauth/authorize", alice.token, req(id)).status.value)
        }
        val code = approve(alice.token, req(archived))
        assertTrue(rpc(alice.token, ClientFrame.newBuilder().setUpdateConversation(UpdateConversation.newBuilder()
            .setConversationId(archived).setArchived(true))).conversations.conversationsList.single().archived)
        assertEquals(400, rest(HttpMethod.Post, "/v1/oauth/authorize", alice.token, req(archived)).status.value)
        assertEquals("invalid_grant", exchange(app, code).oauthError())
        val installs = rest(HttpMethod.Get, "/v1/workspaces/$ws/apps", alice.token).parse(Installations.newBuilder())
        assertEquals(0, installs.installationsCount)
    }

    @Test
    fun `reinstall replaces the token, uninstall and app deletion revoke it`() = orbitsTest {
        val t = team("admin")
        val app = register(t["admin"].token)
        val first = exchange(app, approve(t["admin"].token, authorizeRequest(app, t.workspace.id))).token()
        val second = exchange(app, approve(t["admin"].token, authorizeRequest(app, t.workspace.id))).token()
        assertEquals(first.botUserId, second.botUserId)
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", first.accessToken).status.value)
        assertEquals(200, rest(HttpMethod.Get, "/v1/me", second.accessToken).status.value)

        rest(HttpMethod.Delete, "/v1/workspaces/${t.workspace.id}/apps/${app.app.id}", t["admin"].token).parse(Ok.newBuilder())
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", second.accessToken).status.value)

        val third = exchange(app, approve(t["admin"].token, authorizeRequest(app, t.workspace.id))).token()
        rest(HttpMethod.Delete, "/v1/apps/${app.app.id}", t["admin"].token).parse(Ok.newBuilder())
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", third.accessToken).status.value)
        assertEquals(0, rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/apps", t["admin"].token).parse(Installations.newBuilder()).installationsCount)
    }

    @Test
    fun `consent page cannot be framed`() = orbitsTest {
        val page = client.get("/oauth/authorize?client_id=x&redirect_uri=y")
        assertEquals(200, page.status.value)
        assertEquals("DENY", page.headers["X-Frame-Options"])
        assertTrue(page.bodyAsText().contains("/v1/oauth/authorize"))
    }
}
