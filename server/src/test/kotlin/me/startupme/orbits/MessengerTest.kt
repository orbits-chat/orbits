package me.startupme.orbits

import io.ktor.http.HttpMethod
import io.ktor.server.testing.ApplicationTestBuilder
import me.startupme.orbits.proto.v1.Attachment
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.CreateUpload
import me.startupme.orbits.proto.v1.Error
import me.startupme.orbits.proto.v1.Event
import me.startupme.orbits.proto.v1.FileUrl
import me.startupme.orbits.proto.v1.GetHistory
import me.startupme.orbits.proto.v1.ListConversations
import me.startupme.orbits.proto.v1.MarkRead
import me.startupme.orbits.proto.v1.MessageDeleted
import me.startupme.orbits.proto.v1.MessageEdited
import me.startupme.orbits.proto.v1.MessagePosted
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.PresenceStatus
import me.startupme.orbits.proto.v1.Reaction
import me.startupme.orbits.proto.v1.Redact
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.SetPresence
import me.startupme.orbits.proto.v1.SetScopes
import me.startupme.orbits.proto.v1.SubscribePresence
import me.startupme.orbits.proto.v1.Typing
import me.startupme.orbits.proto.v1.UpdateWorkspace
import me.startupme.orbits.proto.v1.UploadTicket
import me.startupme.orbits.proto.v1.Workspace
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Step 2: edits, deletes, reactions, threads, typing, presence, uploads, read receipts. */
class MessengerTest {
    private val ids = AtomicLong(1000)

    private fun send(conv: Long, plain: Plain.Builder) = ClientFrame.newBuilder().setSend(
        Send.newBuilder().setConversationId(conv).setClientMsgId(ids.incrementAndGet()).setPlain(plain))

    private fun post(conv: Long, text: String, thread: Long = 0, attachments: List<Attachment> = emptyList()) = send(conv,
        Plain.newBuilder().setMessage(MessagePosted.newBuilder().setThreadRootSeq(thread)
            .setContent(Content.newBuilder().setText(text).addAllAttachments(attachments))))

    private fun edit(conv: Long, target: Long, text: String) = send(conv,
        Plain.newBuilder().setEdit(MessageEdited.newBuilder().setTargetSeq(target).setContent(Content.newBuilder().setText(text))))

    private fun delete(conv: Long, target: Long) = send(conv, Plain.newBuilder().setDelete(MessageDeleted.newBuilder().setTargetSeq(target)))

    private fun react(conv: Long, target: Long, emoji: String) = send(conv,
        Plain.newBuilder().setReaction(Reaction.newBuilder().setTargetSeq(target).setEmoji(emoji)))

    private fun dm(t: Team, a: String, b: String) = ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder()
        .setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.DM).addMemberIds(t[b].user.id))

    private suspend fun history(c: Conn, conv: Long): List<Event> =
        c.request(ClientFrame.newBuilder().setGetHistory(GetHistory.newBuilder().setConversationId(conv).setLimit(100))).events.eventsList

    @Test
    fun `edit, react, thread and delete`() = orbitsTest {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val conv = a.request(dm(t, "alice", "bob")).conversations.getConversations(0).id

        val root = a.request(post(conv, "hello")).sendResult.seq
        assertEquals(2, a.request(edit(conv, root, "hello, edited")).sendResult.seq)
        assertEquals(Error.Code.FORBIDDEN, b.request(edit(conv, root, "not yours")).error.code)
        assertEquals(Error.Code.NOT_FOUND, a.request(edit(conv, 2, "edit of an edit")).error.code)

        assertTrue(b.request(react(conv, root, "👍")).hasSendResult())
        assertEquals(Error.Code.INVALID, b.request(react(conv, root, "a b")).error.code)

        val reply = b.request(post(conv, "in thread", thread = root)).sendResult.seq
        assertEquals(Error.Code.INVALID, a.request(post(conv, "nested", thread = reply)).error.code)
        assertEquals(Error.Code.INVALID, a.request(post(conv, "missing root", thread = 999)).error.code)

        // bob cannot delete alice's message without messages:moderate
        rest(HttpMethod.Put, "/v1/workspaces/${t.workspace.id}/members/${t["bob"].user.id}/scopes", t["alice"].token,
            SetScopes.getDefaultInstance()).parse(Ok.newBuilder())
        assertEquals(Error.Code.FORBIDDEN, b.request(delete(conv, root)).error.code)

        val del = a.request(delete(conv, root)).sendResult.seq
        var pushed = b.push(ServerFrame.BodyCase.EVENTS).events.getEvents(0)
        while (pushed.seq != del) pushed = b.push(ServerFrame.BodyCase.EVENTS).events.getEvents(0)
        assertEquals(root, pushed.plain.delete.targetSeq)

        // the original and its edit are wiped; the reaction and thread reply stay
        val byseq = history(b, conv).associateBy { it.seq }
        assertTrue(byseq.getValue(root).hasRedacted())
        assertTrue(byseq.getValue(2).hasRedacted())
        assertEquals("👍", byseq.getValue(3).plain.reaction.emoji)
        assertEquals("in thread", byseq.getValue(reply).plain.message.content.text)
        assertEquals(Error.Code.NOT_FOUND, b.request(react(conv, root, "👍")).error.code)
    }

    @Test
    fun `moderation requires permission a workspace opt-in and a visible reason`() = orbitsTest {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val conv = b.request(dm(t, "bob", "alice")).conversations.getConversations(0).id
        val seq = b.request(post(conv, "spam")).sendResult.seq
        val editSeq = b.request(edit(conv, seq, "edited spam")).sendResult.seq
        val path = "/v1/workspaces/${t.workspace.id}"
        fun redact(target: Long, reason: String = "") = ClientFrame.newBuilder()
            .setRedact(Redact.newBuilder().setConversationId(conv).setSeq(target).setModerationReason(reason))
        suspend fun setPolicy(enabled: Boolean) = rest(HttpMethod.Put, path, t["alice"].token,
            UpdateWorkspace.newBuilder().setModeratorDeletionEnabled(enabled).build()).parse(Workspace.newBuilder())
        assertEquals(Error.Code.FORBIDDEN, a.request(delete(conv, seq)).error.code)
        assertEquals(Error.Code.FORBIDDEN, a.request(redact(seq, "Spam")).error.code)
        assertTrue(setPolicy(true).moderatorDeletionEnabled)
        assertEquals(Error.Code.FORBIDDEN, a.request(redact(seq)).error.code)
        assertEquals(Error.Code.INVALID, a.request(redact(seq, "  ")).error.code)
        val aliceMessage = a.request(post(conv, "alice's message")).sendResult.seq
        assertEquals(Error.Code.FORBIDDEN, b.request(redact(aliceMessage, "Spam")).error.code)
        assertTrue(a.request(redact(seq, "  Spam  ")).hasOk())
        val stored = history(b, conv)
        assertEquals("Spam", stored.single { it.seq == seq }.redacted.moderationReason)
        assertTrue(stored.single { it.seq == editSeq }.hasRedacted())
        val marker = stored.single { it.redacted.targetSeq == seq }
        assertEquals(t["alice"].user.id, marker.senderId)
        assertEquals("Spam", marker.redacted.moderationReason)
        assertEquals(Error.Code.FORBIDDEN, a.request(delete(conv, b.request(post(conv, "another")).sendResult.seq)).error.code)
        assertEquals(false, setPolicy(false).moderatorDeletionEnabled)
        assertEquals(Error.Code.FORBIDDEN, a.request(redact(b.request(post(conv, "not moderated")).sendResult.seq, "Spam")).error.code)
        assertTrue(a.request(delete(conv, aliceMessage)).hasSendResult())
    }

    @Test
    fun `server on locks workspace moderation on`() = orbitsTest(Settings(moderatorDeletion = ModeratorDeletion.ON)) {
        val t = team("alice", "bob")
        val path = "/v1/workspaces/${t.workspace.id}"
        val policy = rest(HttpMethod.Get, path, t["bob"].token).parse(Workspace.newBuilder())
        assertTrue(policy.moderatorDeletionEnabled)
        assertTrue(policy.moderatorDeletionLocked)
        assertEquals(403, rest(HttpMethod.Put, path, t["alice"].token,
            UpdateWorkspace.newBuilder().setModeratorDeletionEnabled(false).build()).status.value)
        assertEquals(false, ModeratorDeletion.OFF.allows(true))
    }

    @Test
    fun `typing goes to the other members and is throttled`() = orbitsTest {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val conv = a.request(dm(t, "alice", "bob")).conversations.getConversations(0).id
        val typing = { kind: Typing.Kind -> ClientFrame.newBuilder().setTyping(Typing.newBuilder().setConversationId(conv).setKind(kind)) }

        assertTrue(a.request(typing(Typing.Kind.TYPING)).hasOk())
        assertTrue(a.request(typing(Typing.Kind.TYPING)).hasOk()) // dropped: within 2.5s
        assertTrue(a.request(typing(Typing.Kind.STOPPED)).hasOk())
        val first = b.push(ServerFrame.BodyCase.TYPING).typing
        assertEquals(t["alice"].user.id, first.userId)
        assertEquals(Typing.Kind.TYPING, first.kind)
        assertEquals(Typing.Kind.STOPPED, b.push(ServerFrame.BodyCase.TYPING).typing.kind)
    }

    @Test
    fun `presence is pushed to subscribers`() = orbitsTest(Settings(openWorkspaceCreation = true)) {
        val t = team("alice", "bob")
        // carol only shares bob's second workspace, not one with alice
        val outsider = signup("carol", invite(t["bob"].token, otherWorkspace(t["bob"].token)))
        val (a, _) = connect(t["alice"].token)
        val subscribe = { ids: List<Long> -> ClientFrame.newBuilder().setSubscribePresence(SubscribePresence.newBuilder().addAllUserIds(ids)) }

        val now = a.request(subscribe(listOf(t["bob"].user.id, outsider.user.id))).presences.presencesList
        assertEquals(listOf(t["bob"].user.id), now.map { it.userId }) // carol shares no workspace with alice
        assertEquals(PresenceStatus.OFFLINE, now.single().status)

        val (b, _) = connect(t["bob"].token)
        assertEquals(PresenceStatus.ONLINE, a.push(ServerFrame.BodyCase.PRESENCE).presence.status)
        val (second, _) = connect(t["bob"].token)
        val away = ClientFrame.newBuilder().setSetPresence(SetPresence.newBuilder().setStatus(PresenceStatus.AWAY))
        val detached = rest(HttpMethod.Post, "/v1/rpc", t["bob"].token, away.build()).parse(ServerFrame.newBuilder())
        assertTrue(detached.hasError())
        b.request(away)
        assertEquals(PresenceStatus.ONLINE, a.request(subscribe(listOf(t["bob"].user.id))).presences.presencesList.single().status)
        second.close()
        assertEquals(PresenceStatus.AWAY, a.push(ServerFrame.BodyCase.PRESENCE).presence.status)
        b.request(ClientFrame.newBuilder().setSetPresence(SetPresence.newBuilder().setStatus(PresenceStatus.ONLINE)))
        assertEquals(PresenceStatus.ONLINE, a.push(ServerFrame.BodyCase.PRESENCE).presence.status)
        b.close()
        assertEquals(PresenceStatus.OFFLINE, a.push(ServerFrame.BodyCase.PRESENCE).presence.status)
    }

    private suspend fun ApplicationTestBuilder.otherWorkspace(token: String) =
        rest(HttpMethod.Post, "/v1/workspaces", token, me.startupme.orbits.proto.v1.CreateWorkspace.newBuilder().setName("other").build())
            .parse(me.startupme.orbits.proto.v1.Workspace.newBuilder()).id

    @Test
    fun `conversation list carries everyone's read position`() = orbitsTest {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val conv = a.request(dm(t, "alice", "bob")).conversations.getConversations(0).id
        a.request(post(conv, "one"))
        b.request(ClientFrame.newBuilder().setMarkRead(MarkRead.newBuilder().setConversationId(conv).setSeq(1)))
        val listed = a.request(ClientFrame.newBuilder().setListConversations(ListConversations.getDefaultInstance()))
            .conversations.getConversations(0)
        assertEquals(mapOf(t["alice"].user.id to 0L, t["bob"].user.id to 1L), listed.memberLastReadSeqMap)
    }

    @Test
    fun `attachments upload to storage and are readable by conversation members only`() = orbitsTest {
        val t = team("alice", "bob", "eve")
        val (a, _) = connect(t["alice"].token)
        val conv = a.request(dm(t, "alice", "bob")).conversations.getConversations(0).id
        val bytes = "fake png bytes".toByteArray()

        val ticket = rest(HttpMethod.Post, "/v1/uploads", t["alice"].token,
            CreateUpload.newBuilder().setName("cat.png").setMime("image/png").setSize(bytes.size.toLong()).build())
            .parse(UploadTicket.newBuilder()).build()
        val attachment = Attachment.newBuilder().setUploadId(ticket.uploadId).setName("spoofed.exe").setWidth(10).build()

        assertEquals(Error.Code.INVALID, a.request(post(conv, "", attachments = listOf(attachment))).error.code) // not uploaded yet
        assertEquals(200, put(ticket, bytes))
        val seq = a.request(post(conv, "", attachments = listOf(attachment))).sendResult.seq

        val stored = history(a, conv).single { it.seq == seq }.plain.message.content.getAttachments(0)
        assertEquals("cat.png", stored.name) // the server's record wins over the client's claim
        assertEquals("image/png", stored.mime)
        assertEquals(bytes.size.toLong(), stored.size)
        assertEquals(10, stored.width)

        val url = rest(HttpMethod.Get, "/v1/uploads/${ticket.uploadId}", t["bob"].token).parse(FileUrl.newBuilder()).url
        assertEquals("fake png bytes", get(url))
        assertEquals(404, rest(HttpMethod.Get, "/v1/uploads/${ticket.uploadId}", t["eve"].token).status.value)

        // an upload binds to one conversation
        val (e, _) = connect(t["eve"].token)
        val other = a.request(dm(t, "alice", "eve")).conversations.getConversations(0).id
        assertEquals(Error.Code.INVALID, a.request(post(other, "", attachments = listOf(attachment))).error.code)
        assertEquals(Error.Code.INVALID, e.request(post(other, "", attachments = listOf(attachment))).error.code)

        // deleting the message deletes the file
        a.request(delete(conv, seq))
        assertEquals(404, rest(HttpMethod.Get, "/v1/uploads/${ticket.uploadId}", t["alice"].token).status.value)
        assertEquals(null, testStorage.size("nonexistent-key"))

        assertEquals(400, rest(HttpMethod.Post, "/v1/uploads", t["alice"].token,
            CreateUpload.newBuilder().setName("huge").setSize(200L * 1024 * 1024).build()).status.value)
    }

    private val http = HttpClient.newHttpClient()

    private fun put(ticket: UploadTicket, bytes: ByteArray): Int {
        val req = HttpRequest.newBuilder(URI(ticket.url)).PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
        ticket.headersMap.forEach { (k, v) -> req.header(k, v) }
        return http.send(req.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
    }

    private fun get(url: String): String = http.send(HttpRequest.newBuilder(URI(url)).build(), HttpResponse.BodyHandlers.ofString()).body()
}
