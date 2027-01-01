package me.startupme.orbits

import io.ktor.http.HttpMethod
import io.ktor.server.testing.ApplicationTestBuilder
import me.startupme.orbits.proto.v1.Attachment
import me.startupme.orbits.proto.v1.Redact
import me.startupme.orbits.proto.v1.MessageEdited
import me.startupme.orbits.proto.v1.JoinChannel
import me.startupme.orbits.proto.v1.CreateBot
import me.startupme.orbits.proto.v1.BotCreated
import me.startupme.orbits.proto.v1.AuthResult
import me.startupme.orbits.proto.v1.ChangePassword
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.CreateUpload
import me.startupme.orbits.proto.v1.CreateWorkspace
import me.startupme.orbits.proto.v1.DeleteAccount
import me.startupme.orbits.proto.v1.DeleteWorkspace
import me.startupme.orbits.proto.v1.LoginRequest
import me.startupme.orbits.proto.v1.MessageDeleted
import me.startupme.orbits.proto.v1.MessagePosted
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.UploadTicket
import me.startupme.orbits.proto.v1.Workspace
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DeletionsTest {
    private val ids = AtomicLong(900_000)

    private suspend fun ApplicationTestBuilder.rpc(who: AuthResult, f: ClientFrame.Builder) =
        rest(HttpMethod.Post, "/v1/rpc", who.token, f.setReqId(1).build()).parse(ServerFrame.newBuilder()).build()

    private suspend fun ApplicationTestBuilder.send(who: AuthResult, conv: Long, plain: Plain.Builder) =
        rpc(who, ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(conv).setClientMsgId(ids.incrementAndGet()).setPlain(plain))).sendResult.seq

    private fun text(t: String) = Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText(t)))

    private suspend fun ApplicationTestBuilder.channel(who: AuthResult, workspace: Long, name: String) = rpc(who, ClientFrame.newBuilder().setCreateConversation(
        CreateConversation.newBuilder().setWorkspaceId(workspace).setKind(Conversation.Kind.CHANNEL).setName(name))).conversations.getConversations(0).id

    private suspend fun ApplicationTestBuilder.workspace(who: AuthResult, name: String) =
        rest(HttpMethod.Post, "/v1/workspaces", who.token, CreateWorkspace.newBuilder().setName(name).build()).parse(Workspace.newBuilder()).build().id

    private fun sql(query: String): List<String> = DriverManager.getConnection(System.getenv("ORBITS_TEST_DB_URL"), "orbits", "orbits").use { c ->
        val st = c.createStatement()
        buildList { if (st.execute(query)) st.resultSet.let { while (it.next()) add(it.getString(1) ?: "null") } }
    }

    /** A process starting on this database, as after a restore. */
    private fun restarted() = currentServices!!.let { Deletions(it.db, testStorage, it.accounts, it.workspaces, it.conversations, it.timeline) }

    @Test
    fun `deletions are logged with their cause and copied`() = orbitsTest {
        testStorage.delete(listOf(Deletions.KEY))
        val t = team("alice", "bob")
        val conv = channel(t["alice"], t.workspace.id, "log")
        val seq = send(t["alice"], conv, text("gone soon"))
        send(t["alice"], conv, Plain.newBuilder().setDelete(MessageDeleted.newBuilder().setTargetSeq(seq)))
        sql("insert into workspace_email_codes (user_id, email, digest, sent_at) values (${t["bob"].user.id}, 'bob@example.com', 'x', 1)")
        rest(HttpMethod.Delete, "/v1/me", t["bob"].token, DeleteAccount.newBuilder().setPassword(PASSWORD).build()).parse(Ok.newBuilder())
        val other = workspace(t["alice"], "other")
        val inOther = channel(t["alice"], other, "inside")
        rest(HttpMethod.Delete, "/v1/workspaces/$other", t["alice"].token, DeleteWorkspace.newBuilder().setConfirmName("other").build()).parse(Ok.newBuilder())

        val logged = sql("select kind || ':' || target || ':' || seq from deletion_log")
        for (e in listOf("4:$conv:$seq", "1:${t["bob"].user.id}:0", "3:$inOther:0", "2:$other:0")) assertEquals(1, logged.count { it == e }, "$e in $logged")
        assertEquals(listOf("0"), sql("select count(*) from workspace_email_codes"))
        assertEquals(listOf("null"), sql("select coalesce(email, password_hash) from users where id = ${t["bob"].user.id}"))

        restarted().sync()
        val copy = assertNotNull(testStorage.read(Deletions.KEY)).lines()
        assertEquals(sql("select id from deletion_log_origin").single(), copy.first())
        assertEquals(logged.size, copy.size - 1)
    }

    @Test
    fun `a restored database erases again what it still holds`() = orbitsTest {
        testStorage.delete(listOf(Deletions.KEY))
        val t = team("alice", "bob")
        val alice = t["alice"]
        val conv = channel(alice, t.workspace.id, "keep")
        val kept = send(alice, conv, text("keep this pineapple"))
        val bytes = "secret plan".toByteArray()
        val ticket = rest(HttpMethod.Post, "/v1/uploads", alice.token, CreateUpload.newBuilder().setName("plan.txt").setMime("text/plain").setSize(bytes.size.toLong()).build())
            .parse(UploadTicket.newBuilder()).build()
        val put = HttpRequest.newBuilder(URI(ticket.url)).PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
        ticket.headersMap.forEach { (k, v) -> put.header(k, v) }
        HttpClient.newHttpClient().send(put.build(), HttpResponse.BodyHandlers.discarding())
        val seq = send(alice, conv, Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText("erase this pineapple").addAttachments(
            Attachment.newBuilder().setUploadId(ticket.uploadId).setName("plan.txt").setMime("text/plain").setSize(bytes.size.toLong())))))
        val doomed = channel(alice, t.workspace.id, "doomed")
        send(alice, doomed, text("doomed"))
        // Alice is its only admin: an ordinary deletion of bob would be refused if he were; a replay must not be.
        val bobs = workspace(alice, "bobs")
        sql("insert into workspace_members (workspace_id, user_id, joined_at) values ($bobs, ${t["bob"].user.id}, 1); " +
            "update workspace_grants set user_id = ${t["bob"].user.id} where workspace_id = $bobs")
        val other = workspace(alice, "other")
        channel(alice, other, "inside")
        currentServices!!.search.catchUp()
        val objectKey = sql("select object_key from uploads where id = ${ticket.uploadId}").single()
        assertEquals(bytes.size.toLong(), testStorage.size(objectKey))

        // The copy outlived the database: it lists deletions these restored rows never saw, and one for a message that is not back.
        val origin = sql("select id from deletion_log_origin").single()
        val entries = listOf("4 $conv $seq", "4 $conv 9999", "3 $doomed 0", "2 $other 0", "1 ${t["bob"].user.id} 0").map { "${UUID.randomUUID()} ${now()} $it" }
        val copy = (listOf(origin) + entries).joinToString("\n")

        // Another database's log is neither replayed nor overwritten.
        val foreign = copy.replace(origin, UUID.randomUUID().toString())
        testStorage.write(Deletions.KEY, foreign)
        restarted().sync()
        assertEquals(foreign, testStorage.read(Deletions.KEY))
        assertEquals(listOf("1"), sql("select count(*) from conversations where id = $doomed"))

        testStorage.write(Deletions.KEY, copy)
        restarted().sync()
        assertEquals(listOf("0"), sql("select count(*) from conversations where id = $doomed"))
        assertEquals(listOf("0"), sql("select count(*) from workspaces where id = $other"))
        assertEquals(listOf("null"), sql("select coalesce(email, password_hash) from users where id = ${t["bob"].user.id} and deleted_at is not null"))
        assertEquals(listOf("0"), sql("select count(*) from sessions where user_id = ${t["bob"].user.id}"))
        assertEquals(listOf("$kept"), sql("select seq from events where conversation_id = $conv and message order by seq"))
        assertEquals(listOf("$kept"), sql("select seq from search_docs where conversation_id = $conv"))
        assertEquals(listOf("0"), sql("select count(*) from events where position('erase this'::bytea in payload) > 0"))
        assertNull(testStorage.size(objectKey))

        // Known now: a later start replays nothing, so new items that reuse a lost id are safe.
        val before = sql("select count(*) from deletion_log")
        restarted().sync()
        assertEquals(before, sql("select count(*) from deletion_log"))
    }

    @Test
    fun `records expire at their retention period and not before`() = orbitsTest {
        val t = team("alice")
        val today = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)
        fun at(z: java.time.ZonedDateTime) = z.toInstant().toEpochMilli()
        val (year, two, log) = Triple(today.minusYears(1), today.minusYears(2), today.minusDays(35))
        for ((name, time) in listOf("expired" to -5L, "kept" to 5L)) {
            sql("insert into feedback (text, client, client_version, created_at) values ('$name', '', '', ${at(year.plusMinutes(time))})")
            sql("insert into admin_audit (occurred_at, actor_id, action) values (${at(two.plusMinutes(time))}, 1, '$name')")
            sql("insert into login_log (at, action, result) values (${at(today.minusDays(90).plusMinutes(time))}, '$name', 'ok')")
            sql("insert into deletion_log (at, kind, target, seq) values (${at(log.plusMinutes(time))}, 4, 1, ${time + 5})")
            sql("insert into abuse_reports (reporter_id, subject_id, conversation_id, seq, reason, details, created_at, closed_at, decision) values (${t["alice"].user.id}, 999, 0, 0, 'spam', '$name', 1, ${at(year.plusMinutes(time))}, 'dismissed')")
        }
        sql("insert into abuse_reports (reporter_id, subject_id, conversation_id, seq, reason, details, created_at) values (${t["alice"].user.id}, 999, 0, 0, 'spam', 'open', 1)")
        currentServices!!.deletions.cleanup(); currentServices!!.reports.cleanup()
        assertEquals(listOf("kept"), sql("select text from feedback"))
        assertEquals(listOf("kept"), sql("select action from admin_audit where action in ('kept', 'expired')"))
        assertEquals(listOf("kept"), sql("select action from login_log where action in ('kept', 'expired')"))
        assertEquals(listOf("10"), sql("select seq from deletion_log where target = 1"))
        assertEquals(listOf("kept", "open"), sql("select details from abuse_reports order by details"))
    }

    @Test
    fun `sign-in and password attempts are recorded without what was typed`() = orbitsTest {
        val t = team("alice", "bob")
        val (alice, bob) = t["alice"] to t["bob"]
        suspend fun login(handle: String, password: String) = rest(HttpMethod.Post, "/v1/auth/login", body = LoginRequest.newBuilder()
            .setHandle(handle).setPassword(password).setDeviceName("d").build()).status.value
        assertEquals(200, login("bob", PASSWORD))
        assertEquals(401, login("bob", "typed-secret-1"))
        assertEquals(401, login("typed-secret-2", "typed-secret-3"))
        suspend fun change(current: String) = rest(HttpMethod.Put, "/v1/me/password", bob.token,
            ChangePassword.newBuilder().setCurrentPassword(current).setNewPassword("another-password").build()).status.value
        assertEquals(403, change("typed-secret-4"))
        assertEquals(200, change(PASSWORD))
        sql("update users set suspended_at = 1 where id = ${alice.user.id}")
        assertEquals(403, login("alice", PASSWORD))
        repeat(9) { login("bob", "typed-secret-5") }
        assertEquals(429, login("bob", "another-password"))

        val rows = sql("select action || ' ' || result || ' ' || coalesce(user_id, 0) from login_log order by id")
        val b = bob.user.id
        assertEquals(listOf("login ok $b", "login rejected $b", "login rejected 0", "password_change rejected $b", "password_change ok $b", "login suspended ${alice.user.id}"), rows.take(6))
        assertEquals("login limited $b", rows.last())
        assertEquals(listOf("0"), sql("select count(*) from login_log l where l::text like '%typed-secret%'"))
    }

    @Test
    fun `a listed support bot erases the inquiries it opened and nothing else`() {
        suspend fun ApplicationTestBuilder.check(listed: Boolean) {
            val t = team("alice", "bob")
            val (alice, bob) = t["alice"] to t["bob"]
            val created = rest(HttpMethod.Post, "/v1/workspaces/${t.workspace.id}/bots", alice.token,
                CreateBot.newBuilder().setHandle("support").setDisplayName("Support").addScopes(Scopes.CHANNELS_CREATE).build()).parse(BotCreated.newBuilder()).build()
            val bot = bob.toBuilder().setToken(created.token).setUser(created.bot.user).build()
            if (listed) assertEquals(BOT, bot.user.id)
            val conv = channel(alice, t.workspace.id, "help")
            for (who in listOf(bot, bob)) rpc(who, ClientFrame.newBuilder().setJoinChannel(JoinChannel.newBuilder().setConversationId(conv)))
            fun reply(text: String, root: Long) = text(text).apply { messageBuilder.threadRootSeq = root }
            suspend fun redact(seq: Long, c: Long = conv) = rpc(bot, ClientFrame.newBuilder().setRedact(Redact.newBuilder().setConversationId(c).setSeq(seq))).hasOk()
            val ask = send(bot, conv, text("question"))
            val answer = send(bob, conv, reply("answer", ask))
            val edit = send(bob, conv, Plain.newBuilder().setEdit(MessageEdited.newBuilder().setTargetSeq(answer).setContent(Content.newBuilder().setText("better"))))
            val other = send(bob, conv, text("unrelated"))
            val inOther = send(bob, conv, reply("unrelated reply", other))
            val group = rpc(bot, ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id)
                .setKind(Conversation.Kind.GROUP).setName("case-1").addMemberIds(bob.user.id))).conversations.getConversations(0).id
            send(bot, group, text("private question"))
            val inGroup = send(bob, group, text("private answer"))
            val bobs = rpc(bob, ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id)
                .setKind(Conversation.Kind.GROUP).setName("bobs").addMemberIds(bot.user.id))).conversations.getConversations(0).id
            val inBobs = send(bob, bobs, text("bob's own group"))

            assertEquals(listOf(listed, listed, listed), listOf(redact(edit), redact(answer), redact(inGroup, group)))
            assertEquals(listOf(false, false, false), listOf(redact(other), redact(inOther), redact(inBobs, bobs)))
            assertEquals(true, redact(ask)) // its own
            assertEquals(listOf(if (listed) "0" else "2"), sql("select count(*) from events where position('better'::bytea in payload) > 0 or position('private answer'::bytea in payload) > 0"))
            assertEquals(listOf("3"), sql("select count(*) from events where position('unrelated'::bytea in payload) > 0 or position('own group'::bytea in payload) > 0"))
        }
        orbitsTest { check(false) }
        orbitsTest(Settings(retentionBots = setOf(BOT))) { check(true) }
    }

    private companion object { const val BOT = 3L } // ids restart with every test's schema: alice, bob, the bot
}
