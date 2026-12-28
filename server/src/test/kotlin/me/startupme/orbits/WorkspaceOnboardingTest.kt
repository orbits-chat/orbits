package me.startupme.orbits

import com.google.protobuf.StringValue
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import me.startupme.orbits.db.Tables.WORKSPACE_ONBOARDING_GRANTS
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.CreateWorkspace
import me.startupme.orbits.proto.v1.DefaultChannels
import me.startupme.orbits.proto.v1.ListConversations
import me.startupme.orbits.proto.v1.Workspace
import me.startupme.orbits.proto.v1.Workspaces
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WorkspaceOnboardingTest {
    @Test
    fun `server serves the page without the PWA and grants are scoped to one workspace`() = orbitsTest(Settings(openSignup = true)) {
        val page = client.get("/onboarding/workspace/")
        assertEquals(200, page.status.value)
        assertEquals("no-store", page.headers["Cache-Control"])
        assertTrue(page.bodyAsText().contains("id=\"onboarding\""))
        assertTrue(page.headers["Content-Security-Policy"]!!.contains("font-src 'self'"))
        for (asset in listOf("onboarding.js", "onboarding.css", "icon-192.png", "manrope-latin.woff2", "orbit.svg")) {
            assertEquals(200, client.get("/onboarding/workspace/$asset").status.value, asset)
        }

        val admin = signup("admin")
        val other = signup("other")
        val issue = "/v1/workspace-onboarding/grant"
        val complete = "/v1/workspace-onboarding/complete"
        val workspaces = "/v1/workspaces"
        val draft = CreateWorkspace.newBuilder().setName("Team").setListed(true).setOpenJoin(true).build()
        assertEquals(401, rest(HttpMethod.Post, issue).status.value)
        assertEquals(403, rest(HttpMethod.Post, issue, other.token).status.value)
        val grant = rest(HttpMethod.Post, issue, admin.token).parse(StringValue.newBuilder()).value
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", grant).status.value)
        assertEquals(401, rest(HttpMethod.Post, workspaces, grant, draft).status.value)
        assertEquals(401, rest(HttpMethod.Post, complete, admin.token, draft).status.value)
        assertEquals(400, rest(HttpMethod.Post, complete, grant, draft.toBuilder().addInviteEmails("person@example.com").build()).status.value)
        assertEquals(0, rest(HttpMethod.Get, workspaces, admin.token).parse(Workspaces.newBuilder()).workspacesCount)
        val setup = draft.toBuilder().addInitialChannels(" #News ").addInitialChannels("help").build()
        for (invalid in listOf(listOf("news"), listOf("#"), listOf("x".repeat(81)), (1..9).map { "channel-$it" })) {
            assertEquals(400, rest(HttpMethod.Post, complete, grant, setup.toBuilder().addAllInitialChannels(invalid).build()).status.value)
        }
        assertEquals(0, rest(HttpMethod.Get, workspaces, admin.token).parse(Workspaces.newBuilder()).workspacesCount)
        val created = rest(HttpMethod.Post, complete, grant, setup).parse(Workspace.newBuilder())
        val retry = rest(HttpMethod.Post, complete, grant, draft.toBuilder().setName("Another").build()).parse(Workspace.newBuilder())
        assertTrue(created.openJoin)
        assertEquals(created.id, retry.id)
        val url = "$workspaces/${created.id}"
        val defaults = rest(HttpMethod.Get, "$url/default-channels", admin.token).parse(DefaultChannels.newBuilder()).channelsList
        assertEquals(listOf("News", "help"), defaults.map { it.name })
        assertTrue(defaults.all { it.autoJoin })
        rest(HttpMethod.Post, "$url/join", other.token).parse(Workspace.newBuilder())
        for (user in listOf(admin, other)) {
            val channels = connect(user.token).first.request(ClientFrame.newBuilder().setListConversations(ListConversations.getDefaultInstance()))
            assertEquals(defaults.map { it.id }.toSet(), channels.conversations.conversationsList.map { it.id }.toSet())
        }
        assertEquals(1, rest(HttpMethod.Get, workspaces, admin.token).parse(Workspaces.newBuilder()).workspacesCount)
        assertEquals(200, rest(HttpMethod.Post, issue, admin.token).status.value)
        assertEquals(401, rest(HttpMethod.Post, complete, grant, draft).status.value)

        val expiring = rest(HttpMethod.Post, issue, admin.token).parse(StringValue.newBuilder()).value
        currentServices!!.outbox.db.tx { dsl ->
            dsl.update(WORKSPACE_ONBOARDING_GRANTS).set(WORKSPACE_ONBOARDING_GRANTS.EXPIRES_AT, 0L).execute()
        }
        assertEquals(401, rest(HttpMethod.Post, complete, expiring, draft).status.value)
        val revoked = rest(HttpMethod.Post, issue, admin.token).parse(StringValue.newBuilder()).value
        assertEquals(200, rest(HttpMethod.Post, "/v1/auth/logout", admin.token).status.value)
        assertEquals(401, rest(HttpMethod.Post, complete, revoked, draft).status.value)
    }
}
