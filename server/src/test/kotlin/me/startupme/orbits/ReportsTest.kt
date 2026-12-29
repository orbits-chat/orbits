package me.startupme.orbits

import io.ktor.http.HttpMethod
import me.startupme.orbits.proto.v1.*
import kotlin.test.*

class ReportsTest {
    @Test fun reportsAreLocalAndPrivate() = orbitsTest(Settings(openSignup = true)) {
        val team = team("admin", "bob", "carol")
        val admin = team["admin"]
        val bob = team["bob"]
        val carol = team["carol"]
        val outside = signup("outside")
        val mine = "/v1/me/reports"
        val queue = "/v1/admin/reports"
        suspend fun rpc(f: ClientFrame.Builder) = rest(HttpMethod.Post, "/v1/rpc", bob.token, f.setReqId(1).build()).parse(ServerFrame.newBuilder())
        suspend fun dm(encrypted: Boolean) = rpc(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder()
            .setWorkspaceId(team.workspace.id).setKind(Conversation.Kind.DM).addMemberIds(carol.user.id).setE2Ee(encrypted))).conversations.getConversations(0).id
        val encrypted = dm(true)
        val plain = dm(false)
        val seq = rpc(ClientFrame.newBuilder().setSend(Send.newBuilder().setClientMsgId(123).setConversationId(plain)
            .setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText("evidence")))))).sendResult.seq
        val report = SubmitReport.newBuilder().setUserId(bob.user.id).setReason("spam").setDetails("private")
        suspend fun submit() = rest(HttpMethod.Post, mine, carol.token, report.build())
        assertEquals(401, rest(HttpMethod.Get, mine).status.value)
        assertEquals(403, rest(HttpMethod.Get, queue, carol.token).status.value)
        assertEquals(404, rest(HttpMethod.Post, mine, outside.token, report.build()).status.value)
        assertEquals(400, rest(HttpMethod.Post, mine, bob.token, report.build()).status.value)
        assertEquals(200, submit().status.value)
        report.setConversationId(encrypted).setSeq(seq).setIncludeText(true)
        assertEquals(403, submit().status.value)
        report.setIncludeText(false)
        assertEquals(403, submit().status.value)
        rest(HttpMethod.Put, "/v1/admin/server-policy", admin.token, ServerPolicy.newBuilder().setPublicServer(true).build())
        report.setConversationId(plain).setIncludeText(true).setBlock(true)
        val id = submit().parse(ReportReceipt.newBuilder()).id
        assertEquals(400, submit().status.value)
        assertEquals(429, submit().status.value)
        assertEquals(bob.user.id, rest(HttpMethod.Get, "/v1/me/blocks", carol.token).parse(BlockedUsers.newBuilder()).usersList.single().id)
        val rows = rest(HttpMethod.Get, queue, admin.token).parse(AbuseReports.newBuilder()).reportsList
        assertEquals(listOf("", "evidence"), rows.map { it.evidence })
        val action = ReviewReport.newBuilder().setDecision("warned").setNote("internal").build()
        assertEquals(403, rest(HttpMethod.Put, "$queue/$id", carol.token, action).status.value)
        assertEquals(200, rest(HttpMethod.Put, "$queue/$id", admin.token, action).status.value)
        assertEquals(403, rest(HttpMethod.Put, "$queue/$id", admin.token, action).status.value)
        val warning = rest(HttpMethod.Get, mine, bob.token).parse(ReportHistory.newBuilder()).reportsList.single()
        assertEquals("warning", warning.status)
        assertEquals(0L, warning.id)
        assertEquals("resolved", rest(HttpMethod.Get, mine, carol.token).parse(ReportHistory.newBuilder()).reportsList.single { it.id == id }.status)
        val service = currentServices!!
        service.db.tx { it.execute("update abuse_reports set closed_at=1 where id=?", id) }
        service.reports.cleanup()
        assertEquals(1, rest(HttpMethod.Get, mine, carol.token).parse(ReportHistory.newBuilder()).reportsCount)
        val againstAdmin = SubmitReport.newBuilder().setUserId(admin.user.id).setReason("other").build()
        assertEquals(200, rest(HttpMethod.Post, mine, bob.token, againstAdmin).status.value)
        assertEquals(1, rest(HttpMethod.Get, queue, admin.token).parse(AbuseReports.newBuilder()).reportsCount)
    }
}
