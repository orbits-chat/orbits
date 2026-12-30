package me.startupme.orbits

import io.ktor.http.HttpMethod
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.CreateWorkspace
import me.startupme.orbits.proto.v1.ListConversationMembers
import me.startupme.orbits.proto.v1.ListConversations
import me.startupme.orbits.proto.v1.MarkRead
import me.startupme.orbits.proto.v1.MessageDeleted
import me.startupme.orbits.proto.v1.MessagePosted
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.Reaction
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.UpdateConversation
import me.startupme.orbits.proto.v1.Workspace
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** ListConversations: workspace filter, activity order and paging, unread counts, previews, big conversations. */
class ConversationListTest {
    private val ids = AtomicLong(40_000)

    private fun create(workspace: Long, kind: Conversation.Kind, members: List<Long>, name: String = "") = ClientFrame.newBuilder()
        .setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(workspace).setKind(kind).addAllMemberIds(members).setName(name))

    private fun plain(conv: Long, plain: Plain.Builder) = ClientFrame.newBuilder().setSend(
        Send.newBuilder().setConversationId(conv).setClientMsgId(ids.incrementAndGet()).setPlain(plain))

    private fun post(conv: Long, text: String, thread: Long = 0) =
        plain(conv, Plain.newBuilder().setMessage(MessagePosted.newBuilder().setThreadRootSeq(thread).setContent(Content.newBuilder().setText(text))))

    private fun list(workspace: Long = 0, cursor: String = "", limit: Int = 0) = ClientFrame.newBuilder()
        .setListConversations(ListConversations.newBuilder().setWorkspaceId(workspace).setCursor(cursor).setLimit(limit))

    /** Users straight into the database (signing up 50+ users through PBKDF2 would take minutes). */
    private fun bulkMembers(workspace: Long, n: Int): List<Long> =
        DriverManager.getConnection(System.getenv("ORBITS_TEST_DB_URL"), "orbits", "orbits").use { c ->
            c.createStatement().executeQuery("""
                with u as (insert into users (handle, email, display_name, created_at)
                  select 'bulk' || i, 'bulk' || i || '@example.com', 'Bulk ' || i, 0 from generate_series(1, $n) i returning id)
                insert into workspace_members (workspace_id, user_id, joined_at) select $workspace, id, 0 from u returning user_id
            """.trimIndent()).use { rs -> generateSequence { if (rs.next()) rs.getLong(1) else null }.toList() }
        }

    @Test
    fun `newest activity first, paged, filtered by workspace`() = orbitsTest(Settings(openWorkspaceCreation = true)) {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val bob = t["bob"].user.id
        val first = a.request(create(t.workspace.id, Conversation.Kind.GROUP, listOf(bob))).conversations.getConversations(0).id
        val second = a.request(create(t.workspace.id, Conversation.Kind.CHANNEL, emptyList(), "general")).conversations.getConversations(0).id
        val third = a.request(create(t.workspace.id, Conversation.Kind.DM, listOf(bob))).conversations.getConversations(0).id
        val other = rest(HttpMethod.Post, "/v1/workspaces", t["alice"].token, CreateWorkspace.newBuilder().setName("side").build()).parse(Workspace.newBuilder())
        val elsewhere = a.request(create(other.id, Conversation.Kind.CHANNEL, emptyList(), "side-chat")).conversations.getConversations(0).id
        Thread.sleep(5)
        a.request(post(first, "bump")) // the oldest conversation becomes the most recent

        assertEquals(listOf(first, elsewhere, third, second), a.request(list()).conversations.conversationsList.map { it.id })
        assertEquals(listOf(first, third, second), a.request(list(t.workspace.id)).conversations.conversationsList.map { it.id })

        val page1 = a.request(list(t.workspace.id, limit = 2)).conversations
        assertEquals(listOf(first, third), page1.conversationsList.map { it.id })
        val page2 = a.request(list(t.workspace.id, cursor = page1.nextCursor, limit = 2)).conversations
        assertEquals(listOf(second), page2.conversationsList.map { it.id })
        assertEquals("", page2.nextCursor)
        assertTrue(page1.getConversations(0).lastActivityAt >= page1.getConversations(1).lastActivityAt)
    }

    @Test
    fun `unread counts only others' top-level messages and the preview follows deletes`() = orbitsTest {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val conv = a.request(create(t.workspace.id, Conversation.Kind.GROUP, listOf(t["bob"].user.id))).conversations.getConversations(0).id

        val one = b.request(post(conv, "one")).sendResult.seq
        val two = b.request(post(conv, "two")).sendResult.seq
        b.request(post(conv, "a reply", thread = one))                                                         // thread reply: not counted
        b.request(plain(conv, Plain.newBuilder().setReaction(Reaction.newBuilder().setTargetSeq(one).setEmoji("👍")))) // reaction: not counted
        a.request(post(conv, "mine"))                                                                          // own: not counted
        a.request(ClientFrame.newBuilder().setUpdateConversation(UpdateConversation.newBuilder().setConversationId(conv).setTopic("t")))

        var mine = a.request(list()).conversations.getConversations(0)
        assertEquals(2, mine.unreadCount)
        assertEquals("mine", mine.lastMessage.plain.message.content.text) // previews show any sender
        assertEquals(1, b.request(list()).conversations.getConversations(0).unreadCount) // for bob, alice's "mine" is unread

        a.request(ClientFrame.newBuilder().setMarkRead(MarkRead.newBuilder().setConversationId(conv).setSeq(one)))
        val partial = a.push(ServerFrame.BodyCase.READ_STATE).readState
        assertEquals(1, partial.unreadCount)
        assertEquals(1, partial.badge)
        a.request(ClientFrame.newBuilder().setMarkRead(MarkRead.newBuilder().setConversationId(conv).setSeq(two)))
        val read = a.push(ServerFrame.BodyCase.READ_STATE).readState
        assertEquals(0, read.unreadCount)
        assertEquals(0, read.badge)
        assertEquals(0, a.request(list()).conversations.getConversations(0).unreadCount)

        // deleting the latest message moves the preview back to the previous one
        val latest = b.request(post(conv, "oops")).sendResult.seq
        mine = a.request(list()).conversations.getConversations(0)
        assertEquals("oops", mine.lastMessage.plain.message.content.text)
        assertEquals(1, mine.unreadCount)
        b.request(plain(conv, Plain.newBuilder().setDelete(MessageDeleted.newBuilder().setTargetSeq(latest))))
        mine = a.request(list()).conversations.getConversations(0)
        assertEquals("mine", mine.lastMessage.plain.message.content.text)
        assertEquals(0, mine.unreadCount)
    }

    @Test
    fun `a locked read does not block send or publish a receipt before commit`() = orbitsTest {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val id = a.request(create(t.workspace.id, Conversation.Kind.DM, listOf(t["bob"].user.id))).conversations.getConversations(0).id
        val seq = b.request(post(id, "incoming")).sendResult.seq
        DriverManager.getConnection(System.getenv("ORBITS_TEST_DB_URL"), "orbits", "orbits").use { lock ->
            lock.autoCommit = false
            lock.prepareStatement("select 1 from members where conversation_id=? and user_id=? for update").use {
                it.setLong(1, id)
                it.setLong(2, t["alice"].user.id)
                assertTrue(it.executeQuery().next())
            }
            a.fire(ClientFrame.newBuilder().setMarkRead(MarkRead.newBuilder().setConversationId(id).setSeq(seq)))
            assertTrue(a.request(post(id, "outgoing")).hasSendResult())
            assertFalse(a.pending().any { it.hasReadState() })
            lock.rollback()
        }
        assertEquals(seq, a.push(ServerFrame.BodyCase.READ_STATE).readState.lastReadSeq)
        a.close(); b.close()
    }

    @Test
    fun `messages without push registrations need no notification job`() = orbitsTest {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val id = a.request(create(t.workspace.id, Conversation.Kind.DM, listOf(t["bob"].user.id))).conversations.getConversations(0).id
        currentServices!!.db.tx { it.execute("alter table outbox add constraint no_notify check (kind <> ${Outbox.Kind.NOTIFY.id}) not valid") }
        assertTrue(a.request(post(id, "no device")).hasSendResult())
        a.close()
    }

    @Test
    fun `fanout shares bytes by codec but not websocket frames`() {
        val hub = Hub()
        val sessions = (1L..2L).map { id ->
            Session(Principal(me.startupme.orbits.proto.v1.User.newBuilder().setId(id).build(), id)).also(hub::add)
        }
        val message = ServerFrame.newBuilder().setReqId(123).build()
        hub.publish(listOf(1L, 2L), message)
        val (a, b) = sessions.map { it.out.tryReceive().getOrThrow() }
        for (codec in listOf(Codec.Binary, Codec.Json)) {
            val first = a.encode(codec)
            val second = b.encode(codec)
            assertTrue(first !== second && first.data === second.data)
            assertTrue(first.data.contentEquals(codec.encode(message).data))
        }
    }

    @Test
    fun `one read batch isolates nonmembers and computes one final badge per user`() = orbitsTest {
        val t = team("alice", "bob", "eve")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val s = currentServices!!
        val alice = s.auth.authenticate(t["alice"].token)!!
        val bob = s.auth.authenticate(t["bob"].token)!!
        val eve = s.auth.authenticate(t["eve"].token)!!
        val first = a.request(create(t.workspace.id, Conversation.Kind.GROUP, listOf(bob.userId))).conversations.getConversations(0).id
        val second = a.request(create(t.workspace.id, Conversation.Kind.DM, listOf(bob.userId))).conversations.getConversations(0).id
        val one = b.request(post(first, "one")).sendResult.seq
        val two = b.request(post(first, "two")).sendResult.seq
        b.request(post(first, "still unread"))
        val last = b.request(post(second, "dm")).sendResult.seq
        val mine = a.request(post(second, "reply")).sendResult.seq
        coroutineScope {
            fun submit(p: Principal, id: Long, seq: Long) = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { s.conversations.markRead(p, MarkRead.newBuilder().setConversationId(id).setSeq(seq).build()) }.exceptionOrNull()
            }
            val valid = listOf(submit(alice, first, one), submit(alice, first, two), submit(alice, first, one),
                submit(alice, second, last), submit(bob, second, mine))
            val denied = submit(eve, first, Long.MAX_VALUE)
            valid.forEach { assertEquals(null, it.await()) }
            assertEquals(notFound("").code, (denied.await() as ApiError).code)
        }
        a.request(list())
        val own = a.pending().filter { it.hasReadState() && it.readState.userId == alice.userId }.map { it.readState }
        assertEquals(2, own.size)
        assertEquals(two, own.single { it.conversationId == first }.lastReadSeq)
        assertEquals(1, own.single { it.conversationId == first }.unreadCount)
        assertEquals(0, own.single { it.conversationId == second }.unreadCount)
        assertTrue(own.all { it.badge == 1 })
        b.request(list())
        assertEquals(0, b.pending().single { it.hasReadState() && it.readState.userId == bob.userId }.readState.badge)
        a.close(); b.close()
    }

    @Test
    fun `read receipts reach peers at 49 but only the reader at 50 and above`() = orbitsTest {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val peers = listOf(t["bob"].user.id) + bulkMembers(t.workspace.id, 49)
        for (size in listOf(49, 50, 51)) {
            val created = a.request(create(t.workspace.id, Conversation.Kind.GROUP, peers.take(size - 1))).conversations.getConversations(0)
            val id = created.id
            assertEquals(if (size <= 50) size else 0, created.memberIdsCount)
            assertEquals(if (size < 50) size else 0, created.memberLastReadSeqCount)
            val seq = b.request(post(id, "hello")).sendResult.seq
            val mark = ClientFrame.newBuilder().setMarkRead(MarkRead.newBuilder().setConversationId(id).setSeq(seq + 10))
            assertEquals(true, a.request(mark).hasOk())
            val own = a.push(ServerFrame.BodyCase.READ_STATE).readState
            assertEquals(seq, own.lastReadSeq)
            assertEquals(0, own.badge)
            assertEquals(true, a.request(mark).hasOk())
            val listed = b.request(list()).conversations.conversationsList.single { it.id == id }
            assertEquals(if (size < 50) size else 0, listed.memberLastReadSeqCount)
            assertEquals(if (size < 50) 1 else 0, b.pending().count { it.hasReadState() && it.readState.conversationId == id })
        }
        a.close(); b.close()
    }

    @Test
    fun `big conversations leave member ids out and page them instead`() = orbitsTest {
        val t = team("alice")
        val (a, _) = connect(t["alice"].token)
        val crowd = bulkMembers(t.workspace.id, 60)
        val small = a.request(create(t.workspace.id, Conversation.Kind.GROUP, crowd.take(10))).conversations.getConversations(0)
        assertEquals(11, small.memberIdsCount)
        val big = a.request(create(t.workspace.id, Conversation.Kind.GROUP, crowd)).conversations.getConversations(0)
        assertEquals(61, big.memberCount)
        assertEquals(0, big.memberIdsCount)
        assertEquals(0, big.memberLastReadSeqCount)

        val listed = a.request(list()).conversations.conversationsList.single { it.id == big.id }
        assertEquals(0, listed.memberIdsCount)
        val pushed = a.push(ServerFrame.BodyCase.CONVERSATION_UPDATED).conversationUpdated.conversation
        assertFalse(pushed.memberIdsCount > INLINE_MEMBER_MAX)

        val all = mutableListOf<Long>()
        var after = 0L
        do {
            val page = a.request(ClientFrame.newBuilder().setListConversationMembers(
                ListConversationMembers.newBuilder().setConversationId(big.id).setAfterId(after).setLimit(25))).conversationMembers
            all += page.userIdsList
            after = page.nextAfterId
        } while (after != 0L)
        assertEquals((crowd + t["alice"].user.id).sorted(), all)
    }
}
