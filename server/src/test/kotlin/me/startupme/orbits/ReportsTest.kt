package me.startupme.orbits

import io.ktor.http.HttpMethod
import me.startupme.orbits.proto.v1.*
import kotlin.test.*

class ReportsTest {
    @Test fun notificationScopesAndDelivery() = orbitsTest(Settings(openSignup = true, openWorkspaceCreation = true)) {
        val owner = signup("owner")
        val team = team("manager", "sender", "reader")
        val manager = team["manager"]
        val ws = team.workspace.id
        val url = "/v1/workspaces/$ws/report-notifications"
        val server = "/v1/admin/report-notifications"
        val bot = rest(HttpMethod.Post, "/v1/workspaces/$ws/bots", manager.token, CreateBot.newBuilder()
            .setHandle("reportbot").build()).parse(BotCreated.newBuilder())
        suspend fun rpc(f: ClientFrame.Builder) = rest(HttpMethod.Post, "/v1/rpc", manager.token, f.setReqId(1).build()).parse(ServerFrame.newBuilder())
        suspend fun channel(name: String) = rpc(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder()
            .setKind(Conversation.Kind.GROUP).setName(name).setWorkspaceId(ws).addMemberIds(bot.bot.user.id)
            .addMemberIds(team["reader"].user.id))).conversations.getConversations(0).id
        val alerts = channel("alerts")
        val source = channel("source")
        val config = ReportNotifications.newBuilder().setChannelId(alerts).setBotToken(bot.token).build()
        assertEquals(403, rest(HttpMethod.Put, server, manager.token, config).status.value)
        assertEquals(403, rest(HttpMethod.Put, url, team["reader"].token, config).status.value)
        assertEquals(400, rest(HttpMethod.Put, url, manager.token, config.toBuilder().setBotToken(manager.token).build()).status.value)
        val saved = rest(HttpMethod.Put, url, manager.token, config).parse(ReportNotifications.newBuilder())
        assertEquals(alerts, saved.channelId)
        assertEquals("", saved.botToken)
        val seq = rpc(ClientFrame.newBuilder().setSend(Send.newBuilder().setClientMsgId(42).setConversationId(source)
            .setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText("private")))))).sendResult.seq
        val receipt = rest(HttpMethod.Post, "/v1/me/reports", team["reader"].token, SubmitReport.newBuilder()
            .setUserId(manager.user.id).setConversationId(source).setSeq(seq).setReason("spam").setIncludeText(true).build()).parse(ReportReceipt.newBuilder())
        val row = rest(HttpMethod.Get, "/v1/admin/reports", owner.token).parse(AbuseReports.newBuilder()).reportsList.single()
        assertEquals(ws, row.workspaceId)
        assertEquals("private", row.evidence)
        assertEquals(0, rest(HttpMethod.Get, url, manager.token).parse(ReportNotifications.newBuilder()).receiptsCount)
        assertEquals(receipt.id, rest(HttpMethod.Get, url, owner.token).parse(ReportNotifications.newBuilder()).receiptsList.single().id)
        val service = currentServices!!
        val revision = service.db.tx { it.fetchOne("select revision from report_notifications where scope_id=?", ws)!![0].toString().toByteArray() }
        service.reports.notify(receipt.id, revision)
        val text = rpc(ClientFrame.newBuilder().setGetHistory(GetHistory.newBuilder().setConversationId(alerts))).events.eventsList
            .single { it.hasPlain() && it.plain.hasMessage() }.plain.message.content.text
        assertEquals("Report #${receipt.id} · ${service.settings.publicUrl.trimEnd('/')}/admin/#/ws/$ws/settings", text)
        assertEquals(200, rest(HttpMethod.Put, url, manager.token, ReportNotifications.getDefaultInstance()).status.value)
        assertEquals(0L, rest(HttpMethod.Get, url, manager.token).parse(ReportNotifications.newBuilder()).channelId)
    }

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
