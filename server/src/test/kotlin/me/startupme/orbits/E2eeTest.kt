package me.startupme.orbits

import com.google.protobuf.ByteString
import io.ktor.http.HttpMethod
import me.startupme.orbits.proto.v1.AckWelcomes
import me.startupme.orbits.proto.v1.Ciphertext
import me.startupme.orbits.proto.v1.ClaimKeyPackages
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.CreateUpload
import me.startupme.orbits.proto.v1.Error
import me.startupme.orbits.proto.v1.FileUrl
import me.startupme.orbits.proto.v1.GetHistory
import me.startupme.orbits.proto.v1.MessagePosted
import me.startupme.orbits.proto.v1.MlsCommit
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.Redact
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.StreamDelta
import me.startupme.orbits.proto.v1.StreamStart
import me.startupme.orbits.proto.v1.SubmitCommit
import me.startupme.orbits.proto.v1.UploadKeyPackages
import me.startupme.orbits.proto.v1.UploadTicket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Step 3: the MLS delivery service. MLS bytes are opaque to the server, so random bytes stand in for them here. */
class E2eeTest {
    private val ids = AtomicLong(9000)
    private fun bytes(s: String) = ByteString.copyFromUtf8(s)

    private fun e2eeDm(t: Team, other: Long) = ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder()
        .setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.DM).addMemberIds(other).setE2Ee(true))

    private fun commit(conv: Long, epoch: Long, welcomeTo: List<Long> = emptyList()) = ClientFrame.newBuilder().setSubmitCommit(
        SubmitCommit.newBuilder().setConversationId(conv).setClientMsgId(ids.incrementAndGet())
            .setCommit(MlsCommit.newBuilder().setEpoch(epoch).setCommit(bytes("commit@$epoch")))
            .apply { if (welcomeTo.isNotEmpty()) setWelcome(bytes("welcome@$epoch")).addAllWelcomeDeviceIds(welcomeTo) })

    private fun cipher(conv: Long, epoch: Long, text: String, uploads: List<Long> = emptyList(), message: Boolean = true) = ClientFrame.newBuilder().setSend(
        Send.newBuilder().setConversationId(conv).setClientMsgId(ids.incrementAndGet()).addAllUploadIds(uploads).setCountsAsUnread(message)
            .setCiphertext(Ciphertext.newBuilder().setEpoch(epoch).setMlsMessage(bytes(text))))

    private fun claim(vararg users: Long) = ClientFrame.newBuilder().setClaimKeyPackages(ClaimKeyPackages.newBuilder().addAllUserIds(users.toList()))

    @Test
    fun `key packages are handed out once per device, then the last resort`() = orbitsTest {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val bob = t["bob"]
        assertTrue(b.request(ClientFrame.newBuilder().setUploadKeyPackages(UploadKeyPackages.newBuilder()
            .addKeyPackages(bytes("kp1")).addKeyPackages(bytes("kp2")).setLastResort(bytes("last")))).hasOk())

        val handedOut = (1..4).map { a.request(claim(bob.user.id)).keyPackages.itemsList.single() }
        assertEquals(listOf("kp1", "kp2", "last", "last"), handedOut.map { it.keyPackage.toStringUtf8() })
        assertEquals(bob.deviceId, handedOut.first().deviceId)
        // the caller's own device is never included; devices with nothing uploaded and unknown users are left out
        assertEquals(0, b.request(claim(bob.user.id)).keyPackages.itemsCount)
        val carol = signup("carol", invite(t["alice"].token, t.workspace.id))
        assertEquals(0, a.request(claim(carol.user.id, 424242)).keyPackages.itemsCount)

        // a signed-out device is not handed out
        rest(HttpMethod.Post, "/v1/auth/logout", bob.token).parse(Ok.newBuilder())
        assertEquals(0, a.request(claim(bob.user.id)).keyPackages.itemsCount)
        assertEquals(Error.Code.INVALID, a.request(ClientFrame.newBuilder().setUploadKeyPackages(
            UploadKeyPackages.newBuilder().addKeyPackages(ByteString.copyFrom(ByteArray(17 * 1024))))).error.code)
    }

    @Test
    fun `commits are ordered by epoch and welcomes wait in the mailbox until acknowledged`() = orbitsTest {
        val t = team("alice", "bob", "eve")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val conv = a.request(e2eeDm(t, t["bob"].user.id)).conversations.getConversations(0)
        assertTrue(conv.e2Ee)
        assertEquals(0, conv.mlsEpoch)

        assertEquals(Error.Code.INVALID, a.request(commit(conv.id, 0, welcomeTo = listOf(t["eve"].deviceId))).error.code) // not a member
        assertTrue(a.request(commit(conv.id, 0, welcomeTo = listOf(t["bob"].deviceId))).hasSendResult())
        assertEquals(Error.Code.EPOCH_CONFLICT, b.request(commit(conv.id, 0)).error.code) // bob lost the race for epoch 0

        val live = b.push(ServerFrame.BodyCase.MLS_WELCOME).mlsWelcome
        assertEquals("welcome@0", live.welcome.toStringUtf8())
        assertEquals(1, live.epoch)
        val history = b.request(ClientFrame.newBuilder().setGetHistory(GetHistory.newBuilder().setConversationId(conv.id))).events
        assertEquals("commit@0", history.getEvents(0).mlsCommit.commit.toStringUtf8())

        // not acknowledged: delivered again on the next connection; acknowledged: gone
        val (b2, _) = connect(t["bob"].token)
        assertEquals(live.id, b2.push(ServerFrame.BodyCase.MLS_WELCOME).mlsWelcome.id)
        b2.request(ClientFrame.newBuilder().setAckWelcomes(AckWelcomes.newBuilder().addIds(live.id)))
        val (b3, _) = connect(t["bob"].token)
        b3.request(ClientFrame.newBuilder().setPing(me.startupme.orbits.proto.v1.Ping.getDefaultInstance()))
        assertTrue(b3.pending().none { it.hasMlsWelcome() })

        assertTrue(b.request(commit(conv.id, 1)).hasSendResult())
        val listed = a.request(ClientFrame.newBuilder().setListConversations(me.startupme.orbits.proto.v1.ListConversations.getDefaultInstance()))
        assertEquals(2, listed.conversations.getConversations(0).mlsEpoch)
    }

    @Test
    fun `ciphertexts must match the current epoch and the conversation mode`() = orbitsTest {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val conv = a.request(e2eeDm(t, t["bob"].user.id)).conversations.getConversations(0).id
        a.request(commit(conv, 0, welcomeTo = listOf(t["bob"].deviceId)))

        val plain = ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(conv).setClientMsgId(ids.incrementAndGet())
            .setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText("oops")))))
        assertEquals(Error.Code.INVALID, a.request(plain).error.code)
        assertEquals(Error.Code.EPOCH_CONFLICT, a.request(cipher(conv, 0, "stale")).error.code)
        assertTrue(a.request(cipher(conv, 1, "secret bytes")).hasSendResult())
        var got = b.push(ServerFrame.BodyCase.EVENTS).events.getEvents(0)
        while (!got.hasCiphertext()) got = b.push(ServerFrame.BodyCase.EVENTS).events.getEvents(0)
        assertEquals("secret bytes", got.ciphertext.mlsMessage.toStringUtf8())

        val plainConv = a.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder()
            .setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.GROUP).addMemberIds(t["bob"].user.id))).conversations.getConversations(0).id
        assertEquals(Error.Code.INVALID, a.request(cipher(plainConv, 0, "x")).error.code)
        assertEquals(Error.Code.INVALID, a.request(commit(plainConv, 0)).error.code)
    }

    @Test
    fun `redact wipes stored ciphertext and its uploads`() = orbitsTest {
        val t = team("alice", "bob", "eve")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val conv = a.request(e2eeDm(t, t["bob"].user.id)).conversations.getConversations(0).id
        val commitSeq = a.request(commit(conv, 0, welcomeTo = listOf(t["bob"].deviceId))).sendResult.seq

        // an encrypted file: the server only sees opaque bytes and the upload id the client declares
        val blob = "AES-GCM encrypted file".toByteArray()
        val ticket = rest(HttpMethod.Post, "/v1/uploads", t["alice"].token,
            CreateUpload.newBuilder().setName("blob").setSize(blob.size.toLong()).build()).parse(UploadTicket.newBuilder()).build()
        val put = HttpRequest.newBuilder(URI(ticket.url)).PUT(HttpRequest.BodyPublishers.ofByteArray(blob))
        ticket.headersMap.forEach { (k, v) -> put.header(k, v) }
        HttpClient.newHttpClient().send(put.build(), HttpResponse.BodyHandlers.discarding())
        val seq = a.request(cipher(conv, 1, "has a file", uploads = listOf(ticket.uploadId))).sendResult.seq
        rest(HttpMethod.Get, "/v1/uploads/${ticket.uploadId}", t["bob"].token).parse(FileUrl.newBuilder())
        assertEquals(404, rest(HttpMethod.Get, "/v1/uploads/${ticket.uploadId}", t["eve"].token).status.value)

        fun redact(s: Long) = ClientFrame.newBuilder().setRedact(Redact.newBuilder().setConversationId(conv).setSeq(s))
        rest(HttpMethod.Put, "/v1/workspaces/${t.workspace.id}/members/${t["bob"].user.id}/scopes", t["alice"].token,
            me.startupme.orbits.proto.v1.SetScopes.getDefaultInstance()).parse(Ok.newBuilder())
        assertEquals(Error.Code.FORBIDDEN, b.request(redact(seq)).error.code)
        assertEquals(Error.Code.INVALID, a.request(redact(commitSeq)).error.code)
        assertTrue(a.request(redact(seq)).hasOk())

        val stored = b.request(ClientFrame.newBuilder().setGetHistory(GetHistory.newBuilder().setConversationId(conv))).events.eventsList.single { it.seq == seq }
        assertTrue(stored.hasRedacted())
        assertEquals(404, rest(HttpMethod.Get, "/v1/uploads/${ticket.uploadId}", t["alice"].token).status.value)
    }

    @Test
    fun `moderation removes ciphertext and leaves a server-authenticated marker`() = orbitsTest(Settings(moderatorDeletion = ModeratorDeletion.ON)) {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val conv = a.request(e2eeDm(t, t["bob"].user.id)).conversations.getConversations(0).id
        a.request(commit(conv, 0, welcomeTo = listOf(t["bob"].deviceId)))
        val seq = b.request(cipher(conv, 1, "ciphertext")).sendResult.seq
        val remove = Redact.newBuilder().setConversationId(conv).setSeq(seq).setModerationReason("Abuse")
        assertTrue(a.request(ClientFrame.newBuilder().setRedact(remove)).hasOk())
        val events = b.request(ClientFrame.newBuilder().setGetHistory(GetHistory.newBuilder().setConversationId(conv))).events.eventsList
        val original = events.single { it.seq == seq }
        assertTrue(original.hasRedacted())
        assertEquals("Abuse", original.redacted.moderationReason)
        val marker = events.single { it.redacted.targetSeq == seq }
        assertEquals(t["alice"].user.id, marker.senderId)
        assertEquals("Abuse", marker.redacted.moderationReason)
    }

    @Test
    fun `e2ee unread counts follow the sender's hint and reach the reader's other devices`() = orbitsTest {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val (b2, _) = connect(t["bob"].token) // bob's second connection, standing in for another device
        val conv = a.request(e2eeDm(t, t["bob"].user.id)).conversations.getConversations(0).id
        a.request(commit(conv, 0, welcomeTo = listOf(t["bob"].deviceId)))
        val first = a.request(cipher(conv, 1, "message 1")).sendResult.seq
        a.request(cipher(conv, 1, "a reaction, encrypted", message = false))
        a.request(cipher(conv, 1, "message 2"))

        val listed = b.request(ClientFrame.newBuilder().setListConversations(me.startupme.orbits.proto.v1.ListConversations.getDefaultInstance())).conversations.getConversations(0)
        assertEquals(2, listed.unreadCount)
        assertEquals("message 2", listed.lastMessage.ciphertext.mlsMessage.toStringUtf8())

        b.request(ClientFrame.newBuilder().setMarkRead(me.startupme.orbits.proto.v1.MarkRead.newBuilder().setConversationId(conv).setSeq(first)))
        val synced = b2.push(ServerFrame.BodyCase.READ_STATE).readState
        assertEquals(1, synced.unreadCount)
        val toAlice = a.push(ServerFrame.BodyCase.READ_STATE).readState
        assertEquals(first, toAlice.lastReadSeq)
        assertEquals(0, toAlice.unreadCount) // other members never see your unread count
    }

    @Test
    fun `streams in e2ee conversations relay ciphertext deltas only`() = orbitsTest {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val conv = a.request(e2eeDm(t, t["bob"].user.id)).conversations.getConversations(0).id
        a.request(ClientFrame.newBuilder().setStreamStart(StreamStart.newBuilder().setConversationId(conv).setStreamId(3)))
        assertEquals(Error.Code.INVALID, a.request(ClientFrame.newBuilder().setStreamDelta(
            StreamDelta.newBuilder().setConversationId(conv).setStreamId(3).setText("leak"))).error.code)
        assertTrue(a.request(ClientFrame.newBuilder().setStreamDelta(StreamDelta.newBuilder().setConversationId(conv).setStreamId(3)
            .setCiphertext(Ciphertext.newBuilder().setEpoch(0).setMlsMessage(bytes("enc-token"))))).hasOk())
        assertEquals("enc-token", b.push(ServerFrame.BodyCase.STREAM_DELTA).streamDelta.ciphertext.mlsMessage.toStringUtf8())
    }
}
