package me.startupme.orbits

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.websocket.CloseReason
import me.startupme.orbits.proto.v1.AdminUsers
import me.startupme.orbits.proto.v1.AdminWorkspaces
import me.startupme.orbits.proto.v1.AppCreated
import me.startupme.orbits.proto.v1.AuthResult
import me.startupme.orbits.proto.v1.AuthorizeRequest
import me.startupme.orbits.proto.v1.AuthorizeResult
import me.startupme.orbits.proto.v1.BotCreated
import me.startupme.orbits.proto.v1.Bots
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateApp
import me.startupme.orbits.proto.v1.CreateBot
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.DeleteAccount
import me.startupme.orbits.proto.v1.DeleteWorkspace
import me.startupme.orbits.proto.v1.GetHistory
import me.startupme.orbits.proto.v1.Invites
import me.startupme.orbits.proto.v1.LoginRequest
import me.startupme.orbits.proto.v1.Membership
import me.startupme.orbits.proto.v1.MessagePosted
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.ServerStats
import me.startupme.orbits.proto.v1.SetSuspension
import me.startupme.orbits.proto.v1.UpdateApp
import me.startupme.orbits.proto.v1.UpdateWorkspace
import me.startupme.orbits.proto.v1.WebhookDeliveries
import me.startupme.orbits.proto.v1.Workspace
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** P1: workspace management, member join/leave pushes, server administration, account deletion, app updates. */
class AdminTest {
    private val ids = AtomicLong(100_000)

    private suspend fun ApplicationTestBuilder.rpc(who: AuthResult, f: ClientFrame.Builder) =
        rest(HttpMethod.Post, "/v1/rpc", who.token, f.setReqId(1).build()).parse(ServerFrame.newBuilder()).build()

    private fun post(conv: Long, text: String) = ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(conv).setClientMsgId(ids.incrementAndGet())
        .setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText(text)))))

    private fun group(t: Team, vararg members: Long) = ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder()
        .setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.GROUP).addAllMemberIds(members.toList()))

    @Test
    fun `members hear about joins, leaves and renames`() = orbitsTest {
        val t = team("alice")
        val (a, _) = connect(t["alice"].token)
        val bob = signup("bob", invite(t["alice"].token, t.workspace.id))
        val joined = a.push(ServerFrame.BodyCase.WORKSPACE_MEMBER_JOINED).workspaceMemberJoined
        assertEquals("bob", joined.member.user.handle)
        assertEquals("", joined.member.email) // never in pushes

        assertEquals(403, rest(HttpMethod.Put, "/v1/workspaces/${t.workspace.id}", bob.token, UpdateWorkspace.newBuilder().setName("x").build()).status.value)
        assertEquals("Renamed", rest(HttpMethod.Put, "/v1/workspaces/${t.workspace.id}", t["alice"].token, UpdateWorkspace.newBuilder().setName("Renamed").build())
            .parse(Workspace.newBuilder()).name)
        assertEquals("Renamed", a.push(ServerFrame.BodyCase.WORKSPACE_UPDATED).workspaceUpdated.name)

        rest(HttpMethod.Delete, "/v1/workspaces/${t.workspace.id}/members/${bob.user.id}", bob.token).parse(Ok.newBuilder())
        assertEquals(bob.user.id, a.push(ServerFrame.BodyCase.WORKSPACE_MEMBER_LEFT).workspaceMemberLeft.userId)
    }

    @Test
    fun `invites can be listed and revoked, and a workspace deleted only by name`() = orbitsTest {
        val t = team("alice", "bob")
        val code = invite(t["alice"].token, t.workspace.id)
        val listed = rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/invites", t["alice"].token).parse(Invites.newBuilder())
        assertEquals(2, listed.invitesCount) // the team's invite and this one
        val id = listed.invitesList.first().id
        assertEquals(Tokens.hash(code), id) // newest first; the id is not the code
        assertEquals(403, rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/invites", t["bob"].token).status.value) // bob holds channels:create only
        rest(HttpMethod.Delete, "/v1/workspaces/${t.workspace.id}/invites/$id", t["alice"].token).parse(Ok.newBuilder())
        assertEquals(1, rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/invites", t["alice"].token).parse(Invites.newBuilder()).invitesCount)
        assertEquals(404, signupRaw("carol", invite = code).status.value)

        val (b, _) = connect(t["bob"].token)
        val conv = rpc(t["alice"], group(t, t["bob"].user.id)).conversations.getConversations(0).id
        rpc(t["alice"], post(conv, "soon gone"))
        val bot = rest(HttpMethod.Post, "/v1/workspaces/${t.workspace.id}/bots", t["alice"].token, CreateBot.newBuilder().setHandle("helper").build())
            .parse(BotCreated.newBuilder()).build()

        assertEquals(400, rest(HttpMethod.Delete, "/v1/workspaces/${t.workspace.id}", t["alice"].token, DeleteWorkspace.newBuilder().setConfirmName("nope").build()).status.value)
        rest(HttpMethod.Delete, "/v1/workspaces/${t.workspace.id}", t["alice"].token, DeleteWorkspace.newBuilder().setConfirmName("team").build()).parse(Ok.newBuilder())
        assertEquals(t.workspace.id, b.push(ServerFrame.BodyCase.WORKSPACE_REMOVED).workspaceRemoved.workspaceId)
        assertEquals(me.startupme.orbits.proto.v1.Error.Code.NOT_FOUND, rpc(t["bob"], ClientFrame.newBuilder()
            .setGetHistory(GetHistory.newBuilder().setConversationId(conv))).error.code)
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", bot.token).status.value)
        assertEquals(0, rest(HttpMethod.Get, "/v1/workspaces", t["bob"].token).parse(me.startupme.orbits.proto.v1.Workspaces.newBuilder()).workspacesCount)
    }

    @Test
    fun `the console is served locked down, and server admins read workspaces they are not in`() = orbitsTest {
        val page = client.get("/admin/")
        assertEquals(200, page.status.value)
        assertTrue(page.bodyAsText().contains("admin.js"))
        assertTrue(page.headers["Content-Security-Policy"]!!.contains("default-src 'self'"))
        assertEquals("DENY", client.get("/admin/admin.js").headers["X-Frame-Options"])
        assertEquals("/admin/", client.config { followRedirects = false }.get("/admin").headers["Location"])
        assertEquals(Settings().sourceUrl, client.config { followRedirects = false }.get("/source").headers["Location"]) // AGPL 13

        val t = team("alice", "bob")
        val other = rest(HttpMethod.Post, "/v1/workspaces", t["alice"].token, me.startupme.orbits.proto.v1.CreateWorkspace.newBuilder().setName("other").build())
            .parse(Workspace.newBuilder()).build()
        rest(HttpMethod.Put, "/v1/workspaces/${t.workspace.id}/members/${t["bob"].user.id}/scopes", t["alice"].token,
            me.startupme.orbits.proto.v1.SetScopes.newBuilder().addScopes(Scopes.WORKSPACE_ADMIN).build()).parse(Ok.newBuilder()) // someone stays in charge
        rest(HttpMethod.Delete, "/v1/workspaces/${t.workspace.id}/members/${t["alice"].user.id}", t["alice"].token).parse(Ok.newBuilder())
        val members = rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/members", t["alice"].token).parse(me.startupme.orbits.proto.v1.Members.newBuilder())
        assertEquals(listOf("bob"), members.membersList.map { it.user.handle })
        assertTrue(members.membersList.single().email.isNotEmpty()) // admins see emails
        rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/bots", t["alice"].token).parse(Bots.newBuilder())
        assertEquals(404, rest(HttpMethod.Get, "/v1/workspaces/${other.id}/members", t["bob"].token).status.value) // not for others
    }

    @Test
    fun `server admins list, suspend and count`() = orbitsTest {
        val t = team("alice", "bob")
        val (alice, bob) = t["alice"] to t["bob"]
        assertEquals(403, rest(HttpMethod.Get, "/v1/admin/users", bob.token).status.value)
        val found = rest(HttpMethod.Get, "/v1/admin/users?query=bob@", alice.token).parse(AdminUsers.newBuilder())
        assertEquals(listOf("bob"), found.usersList.map { it.user.handle })
        assertEquals(1, found.usersList.single().workspaceCount)
        val page = rest(HttpMethod.Get, "/v1/admin/users?limit=1", alice.token).parse(AdminUsers.newBuilder())
        assertEquals(listOf("alice"), page.usersList.map { it.user.handle })
        assertEquals(listOf("bob"), rest(HttpMethod.Get, "/v1/admin/users?limit=1&after_id=${page.nextAfterId}", alice.token).parse(AdminUsers.newBuilder()).usersList.map { it.user.handle })

        val (b, _) = connect(bob.token)
        assertEquals(400, rest(HttpMethod.Put, "/v1/admin/users/${alice.user.id}/suspension", alice.token, SetSuspension.newBuilder().setSuspended(true).build()).status.value)
        val suspended = rest(HttpMethod.Put, "/v1/admin/users/${bob.user.id}/suspension", alice.token, SetSuspension.newBuilder().setSuspended(true).build()).parse(me.startupme.orbits.proto.v1.AdminUser.newBuilder())
        assertTrue(suspended.suspendedAt > 0)
        assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, b.closeReason()?.code)
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", bob.token).status.value)
        val login = LoginRequest.newBuilder().setHandle("bob").setPassword(PASSWORD).build()
        assertEquals(403, rest(HttpMethod.Post, "/v1/auth/login", body = login).status.value)
        rest(HttpMethod.Put, "/v1/admin/users/${bob.user.id}/suspension", alice.token, SetSuspension.newBuilder().setSuspended(false).build()).parse(me.startupme.orbits.proto.v1.AdminUser.newBuilder())
        rest(HttpMethod.Post, "/v1/auth/login", body = login).parse(AuthResult.newBuilder())

        val stats = rest(HttpMethod.Get, "/v1/admin/stats", alice.token).parse(ServerStats.newBuilder())
        assertEquals(2, stats.users)
        assertEquals(1, stats.workspaces)
        val workspaces = rest(HttpMethod.Get, "/v1/admin/workspaces", alice.token).parse(AdminWorkspaces.newBuilder())
        assertEquals(2, workspaces.workspacesList.single().memberCount)
        assertEquals(false, workspaces.workspacesList.single().listed)
        rest(HttpMethod.Post, "/v1/workspaces", alice.token, me.startupme.orbits.proto.v1.CreateWorkspace.newBuilder().setName("public").setListed(true).setOpenJoin(true).build())
            .parse(Workspace.newBuilder())
        val public = rest(HttpMethod.Get, "/v1/admin/workspaces", alice.token).parse(AdminWorkspaces.newBuilder()).workspacesList.last()
        assertTrue(public.listed && public.openJoin)
    }

    @Test
    fun `accounts can be deleted by their owner or an admin, never the last admin`() = orbitsTest(Settings(openSignup = true)) {
        val t = team("alice", "bob", "carol")
        val (alice, bob, carol) = Triple(t["alice"], t["bob"], t["carol"])
        val conv = rpc(alice, group(t, bob.user.id, carol.user.id)).conversations.getConversations(0).id
        rpc(bob, post(conv, "my last words"))

        assertEquals(403, rest(HttpMethod.Delete, "/v1/me", bob.token, DeleteAccount.newBuilder().setPassword("wrong-one").build()).status.value)
        rest(HttpMethod.Delete, "/v1/me", bob.token, DeleteAccount.newBuilder().setPassword(PASSWORD).build()).parse(Ok.newBuilder())
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", bob.token).status.value)
        val history = rpc(alice, ClientFrame.newBuilder().setGetHistory(GetHistory.newBuilder().setConversationId(conv))).events.eventsList
        assertEquals("my last words", history.single { it.hasPlain() }.plain.message.content.text) // messages stay
        val left = history.last().membership
        assertEquals(Membership.Change.LEFT to bob.user.id, left.change to left.userId)
        signup("bob") // the handle is free again

        rest(HttpMethod.Delete, "/v1/admin/users/${carol.user.id}", alice.token).parse(Ok.newBuilder())
        val removed = rpc(alice, ClientFrame.newBuilder().setGetHistory(GetHistory.newBuilder().setConversationId(conv))).events.eventsList.last().membership
        assertEquals(Membership.Change.REMOVED to alice.user.id, removed.change to removed.actorId)
        assertEquals(400, rest(HttpMethod.Delete, "/v1/me", alice.token, DeleteAccount.newBuilder().setPassword(PASSWORD).build()).status.value) // last admin
    }

    @Test
    fun `apps can be updated, and webhook deliveries are recorded`() {
        val hook = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/hook") { ex -> ex.requestBody.readAllBytes(); ex.sendResponseHeaders(204, -1); ex.close() }
            start()
        }
        try {
            orbitsTest(Settings(webhookAllowPrivate = true)) {
                val t = team("alice", "bob")
                val alice = t["alice"]
                val app = rest(HttpMethod.Post, "/v1/apps", alice.token, CreateApp.newBuilder().setName("Sync").addRedirectUris("https://app.test/cb")
                    .addScopes(Scopes.CHANNELS_CREATE).build()).parse(AppCreated.newBuilder()).build()
                val code = rest(HttpMethod.Post, "/v1/oauth/authorize", alice.token, AuthorizeRequest.newBuilder().setClientId(app.app.clientId)
                    .setRedirectUri("https://app.test/cb").setWorkspaceId(t.workspace.id).build()).parse(AuthorizeResult.newBuilder()).redirectUrl
                    .substringAfter("code=").substringBefore("&")
                client.submitFormToken(app, code)

                val updated = rest(HttpMethod.Put, "/v1/apps/${app.app.id}", alice.token, UpdateApp.newBuilder().setName("Sync Pro")
                    .setWebhookUrl("http://127.0.0.1:${hook.address.port}/hook").build()).parse(AppCreated.newBuilder())
                assertEquals("Sync Pro", updated.app.name)
                assertTrue(updated.webhookSecret.isNotEmpty())
                val installed = rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/bots", alice.token).parse(Bots.newBuilder()).botsList.single()
                assertEquals("Sync Pro", installed.user.displayName)
                val installs = rest(HttpMethod.Get, "/v1/apps/${app.app.id}/installations", alice.token).parse(me.startupme.orbits.proto.v1.Installations.newBuilder())
                assertEquals(listOf(t.workspace.id to installed.user.id), installs.installationsList.map { it.workspaceId to it.bot.id })
                assertEquals(listOf(Scopes.CHANNELS_CREATE), installs.installationsList.single().scopesList)
                assertEquals(404, rest(HttpMethod.Get, "/v1/apps/${app.app.id}/installations", t["bob"].token).status.value)
                val probe = rest(HttpMethod.Post, "/v1/apps/${app.app.id}/webhook-test", alice.token).parse(me.startupme.orbits.proto.v1.WebhookDelivery.newBuilder())
                assertTrue(probe.delivered)
                assertEquals(204, probe.httpStatus)

                val conv = rpc(alice, group(t, installed.user.id)).conversations.getConversations(0).id
                rpc(alice, post(conv, "for the app"))
                Thread.sleep(1000)
                val deliveries = rest(HttpMethod.Get, "/v1/apps/${app.app.id}/webhook-deliveries", alice.token).parse(WebhookDeliveries.newBuilder())
                assertTrue(deliveries.deliveriesList.isNotEmpty())
                val d = deliveries.deliveriesList.first()
                assertTrue(d.delivered)
                assertEquals(204, d.httpStatus)
                assertEquals(404, rest(HttpMethod.Get, "/v1/apps/${app.app.id}/webhook-deliveries", t["bob"].token).status.value) // not bob's app

                // bots page
                repeat(3) { rest(HttpMethod.Post, "/v1/workspaces/${t.workspace.id}/bots", alice.token, CreateBot.newBuilder().setHandle("b$it").build()).parse(BotCreated.newBuilder()) }
                val first = rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/bots?limit=2", alice.token).parse(Bots.newBuilder())
                assertEquals(2, first.botsCount)
                val rest = rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/bots?limit=2&after_id=${first.nextAfterId}", alice.token).parse(Bots.newBuilder())
                assertEquals(2, rest.botsCount)
                assertEquals(0, rest.nextAfterId)
            }
        } finally {
            hook.stop(0)
        }
    }

    /** Returns the access token. */
    private suspend fun io.ktor.client.HttpClient.submitFormToken(app: AppCreated, code: String): String {
        val r = submitForm("/oauth/token", io.ktor.http.parameters {
            append("grant_type", "authorization_code"); append("code", java.net.URLDecoder.decode(code, Charsets.UTF_8))
            append("redirect_uri", "https://app.test/cb"); append("client_id", app.app.clientId); append("client_secret", app.clientSecret)
        })
        assertEquals(200, r.status.value)
        return r.bodyAsText().substringAfter("\"access_token\":\"").substringBefore("\"")
    }

    @Test
    fun `server admins list, suspend and delete apps`() = orbitsTest {
        val t = team("alice", "bob")
        val (alice, bob) = t["alice"] to t["bob"]
        val app = rest(HttpMethod.Post, "/v1/apps", bob.token, CreateApp.newBuilder().setName("Shady").addRedirectUris("https://app.test/cb")
            .addScopes(Scopes.CHANNELS_CREATE).build()).parse(AppCreated.newBuilder()).build()
        val authorize = AuthorizeRequest.newBuilder().setClientId(app.app.clientId).setRedirectUri("https://app.test/cb").setWorkspaceId(t.workspace.id).build()
        fun code(r: AuthorizeResult) = r.redirectUrl.substringAfter("code=").substringBefore("&")
        val token = client.submitFormToken(app, code(rest(HttpMethod.Post, "/v1/oauth/authorize", alice.token, authorize).parse(AuthorizeResult.newBuilder()).build()))
        assertEquals(200, rest(HttpMethod.Get, "/v1/me", token).status.value)

        assertEquals(403, rest(HttpMethod.Get, "/v1/admin/apps", bob.token).status.value)
        val listed = rest(HttpMethod.Get, "/v1/admin/apps?query=sha", alice.token).parse(me.startupme.orbits.proto.v1.AdminApps.newBuilder())
        assertEquals(listOf("Shady" to "bob"), listed.appsList.map { it.app.name to it.owner.handle })
        assertEquals(1, listed.appsList.single().installationCount)

        val (botConn, _) = connect(token)
        val suspended = rest(HttpMethod.Put, "/v1/admin/apps/${app.app.id}/suspension", alice.token, SetSuspension.newBuilder().setSuspended(true).build())
            .parse(me.startupme.orbits.proto.v1.AdminApp.newBuilder())
        assertTrue(suspended.suspendedAt > 0)
        assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, botConn.closeReason()?.code)
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", token).status.value) // the bot's token stops working
        assertEquals(404, rest(HttpMethod.Get, "/v1/oauth/app?client_id=${app.app.clientId}&redirect_uri=https://app.test/cb").status.value)
        assertEquals(404, rest(HttpMethod.Post, "/v1/oauth/authorize", alice.token, authorize).status.value) // nobody can install it

        rest(HttpMethod.Put, "/v1/admin/apps/${app.app.id}/suspension", alice.token, SetSuspension.newBuilder().setSuspended(false).build())
            .parse(me.startupme.orbits.proto.v1.AdminApp.newBuilder())
        assertEquals(200, rest(HttpMethod.Get, "/v1/me", token).status.value) // restored

        rest(HttpMethod.Delete, "/v1/admin/apps/${app.app.id}", alice.token).parse(Ok.newBuilder())
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", token).status.value)
        assertEquals(0, rest(HttpMethod.Get, "/v1/apps", bob.token).parse(me.startupme.orbits.proto.v1.Apps.newBuilder()).appsCount)
    }
}
