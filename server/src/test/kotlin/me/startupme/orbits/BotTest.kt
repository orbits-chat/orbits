package me.startupme.orbits

import com.sun.net.httpserver.HttpServer
import io.ktor.http.HttpMethod
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.websocket.CloseReason
import me.startupme.orbits.proto.v1.ActionInvoked
import me.startupme.orbits.proto.v1.Block
import me.startupme.orbits.proto.v1.BotCreated
import me.startupme.orbits.proto.v1.Bots
import me.startupme.orbits.proto.v1.Button
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateBot
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.Error
import me.startupme.orbits.proto.v1.LoginRequest
import me.startupme.orbits.proto.v1.Members
import me.startupme.orbits.proto.v1.MessageEdited
import me.startupme.orbits.proto.v1.MessagePosted
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.Select
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.StreamCancel
import me.startupme.orbits.proto.v1.StreamDelta
import me.startupme.orbits.proto.v1.StreamEnd
import me.startupme.orbits.proto.v1.StreamStart
import me.startupme.orbits.proto.v1.Typing
import java.net.InetSocketAddress
import java.sql.DriverManager
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Step 4: bot accounts, agent streaming, blocks/actions, webhooks, HTTP RPC. */
class BotTest {
    private val ids = AtomicLong(5000)

    private suspend fun ApplicationTestBuilder.bot(t: Team, handle: String, webhook: String = "", scopes: List<String> = emptyList()) =
        rest(HttpMethod.Post, "/v1/workspaces/${t.workspace.id}/bots", t[t.users.keys.first()].token,
            CreateBot.newBuilder().setHandle(handle).setDisplayName("Agent").setWebhookUrl(webhook).addAllScopes(scopes).build())
            .parse(BotCreated.newBuilder()).build()

    private fun dm(t: Team, other: Long) = ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder()
        .setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.DM).addMemberIds(other))

    private fun send(conv: Long, content: Content.Builder) = Send.newBuilder().setConversationId(conv)
        .setClientMsgId(ids.incrementAndGet()).setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(content)))

    private fun text(conv: Long, text: String) = ClientFrame.newBuilder().setSend(send(conv, Content.newBuilder().setText(text)))

    @Test
    fun `admins create bots whose tokens work everywhere and never idle out`() = orbitsTest {
        val t = team("admin", "bob")
        assertEquals(403, rest(HttpMethod.Post, "/v1/workspaces/${t.workspace.id}/bots", t["bob"].token,
            CreateBot.newBuilder().setHandle("nope").build()).status.value)

        val created = bot(t, "helper")
        assertTrue(created.bot.user.isBot)
        assertEquals(listOf(Scopes.CHANNELS_CREATE), created.bot.scopesList)
        val (b, ready) = connect(created.token)
        assertTrue(ready.ready.user.isBot)
        assertTrue(b.request(dm(t, t["bob"].user.id)).hasConversations()) // a bot is a workspace member

        val listed = rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/bots", t["bob"].token).parse(Bots.newBuilder())
        assertEquals(listOf("helper"), listed.botsList.map { it.user.handle })
        assertEquals(401, rest(HttpMethod.Post, "/v1/auth/login", body = LoginRequest.newBuilder().setHandle("helper").setPassword("whatever1").build()).status.value)
        assertEquals(400, rest(HttpMethod.Post, "/v1/workspaces/${t.workspace.id}/bots", t["admin"].token,
            CreateBot.newBuilder().setHandle("helper").build()).status.value)

        // all sessions look a year old: people are signed out, bots are not
        DriverManager.getConnection(System.getenv("ORBITS_TEST_DB_URL"), "orbits", "orbits").use {
            it.createStatement().execute("update sessions set last_used_at = 0")
        }
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", t["bob"].token).status.value)
        assertEquals(200, rest(HttpMethod.Get, "/v1/me", created.token).status.value)
    }

    @Test
    fun `rotating or deleting a bot revokes its token`() = orbitsTest {
        val t = team("admin")
        val created = bot(t, "helper")
        val (b, _) = connect(created.token)
        val rotated = rest(HttpMethod.Post, "/v1/workspaces/${t.workspace.id}/bots/${created.bot.user.id}/token", t["admin"].token)
            .parse(BotCreated.newBuilder()).build()
        assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, b.closeReason()?.code)
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", created.token).status.value)
        assertEquals(200, rest(HttpMethod.Get, "/v1/me", rotated.token).status.value)

        rest(HttpMethod.Delete, "/v1/workspaces/${t.workspace.id}/bots/${created.bot.user.id}", t["admin"].token).parse(Ok.newBuilder())
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", rotated.token).status.value)
        val members = rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/members", t["admin"].token).parse(Members.newBuilder())
        assertFalse(members.membersList.any { it.user.isBot })
    }

    @Test
    fun `an agent streams a reply that ends as a stored message`() = orbitsTest {
        val t = team("alice")
        val agent = bot(t, "agent")
        val (a, _) = connect(t["alice"].token)
        val (g, _) = connect(agent.token)
        val conv = a.request(dm(t, agent.bot.user.id)).conversations.getConversations(0).id

        // THINKING then TOOL_USE right after: a change of kind is never throttled
        g.request(ClientFrame.newBuilder().setTyping(Typing.newBuilder().setConversationId(conv).setKind(Typing.Kind.THINKING)))
        g.request(ClientFrame.newBuilder().setTyping(Typing.newBuilder().setConversationId(conv).setKind(Typing.Kind.TOOL_USE)))
        assertEquals(Typing.Kind.THINKING, a.push(ServerFrame.BodyCase.TYPING).typing.kind)
        assertEquals(Typing.Kind.TOOL_USE, a.push(ServerFrame.BodyCase.TYPING).typing.kind)

        assertTrue(g.request(ClientFrame.newBuilder().setStreamStart(StreamStart.newBuilder().setConversationId(conv).setStreamId(7))).hasOk())
        val started = a.push(ServerFrame.BodyCase.STREAM_START).streamStart
        assertEquals(agent.bot.user.id, started.senderId)
        assertEquals(Error.Code.INVALID, g.request(ClientFrame.newBuilder().setStreamStart(StreamStart.newBuilder().setConversationId(conv).setStreamId(7))).error.code)

        for (piece in listOf("Hel", "lo ", "there")) {
            g.fire(ClientFrame.newBuilder().setStreamDelta(StreamDelta.newBuilder().setConversationId(conv).setStreamId(7).setText(piece)))
        }
        assertEquals("Hel", a.push(ServerFrame.BodyCase.STREAM_DELTA).streamDelta.text)
        assertEquals("lo ", a.push(ServerFrame.BodyCase.STREAM_DELTA).streamDelta.text)
        assertEquals("there", a.push(ServerFrame.BodyCase.STREAM_DELTA).streamDelta.text)
        // alice cannot write into the agent's stream
        assertEquals(Error.Code.NOT_FOUND, a.request(ClientFrame.newBuilder().setStreamDelta(
            StreamDelta.newBuilder().setConversationId(conv).setStreamId(7).setText("x"))).error.code)

        val end = g.request(ClientFrame.newBuilder().setStreamEnd(StreamEnd.newBuilder().setStreamId(7)
            .setFinal(send(conv, Content.newBuilder().setText("Hello there")))))
        assertTrue(end.hasSendResult())
        val stored = a.push(ServerFrame.BodyCase.EVENTS).events.getEvents(0).plain.message
        assertEquals("Hello there", stored.content.text)
        assertEquals(7, stored.streamId)
        assertEquals(Error.Code.NOT_FOUND, g.request(ClientFrame.newBuilder().setStreamDelta(
            StreamDelta.newBuilder().setConversationId(conv).setStreamId(7).setText("late"))).error.code)
    }

    @Test
    fun `members can cancel a stream and a dropped agent kills it`() = orbitsTest {
        val t = team("alice")
        val agent = bot(t, "agent")
        val (a, _) = connect(t["alice"].token)
        val (g, _) = connect(agent.token)
        val conv = a.request(dm(t, agent.bot.user.id)).conversations.getConversations(0).id
        g.request(ClientFrame.newBuilder().setStreamStart(StreamStart.newBuilder().setConversationId(conv).setStreamId(1)))

        assertTrue(a.request(ClientFrame.newBuilder().setStreamCancel(StreamCancel.newBuilder().setConversationId(conv).setStreamId(1))).hasOk())
        assertEquals(t["alice"].user.id, g.push(ServerFrame.BodyCase.STREAM_CANCEL).streamCancel.userId)
        assertEquals(1, a.push(ServerFrame.BodyCase.STREAM_CANCEL).streamCancel.streamId) // everyone hears it, alice too
        assertEquals(Error.Code.INVALID, g.request(ClientFrame.newBuilder().setStreamDelta(
            StreamDelta.newBuilder().setConversationId(conv).setStreamId(1).setText("more"))).error.code)
        // the partial answer can still be kept
        assertTrue(g.request(ClientFrame.newBuilder().setStreamEnd(StreamEnd.newBuilder().setStreamId(1)
            .setFinal(send(conv, Content.newBuilder().setText("partial"))))).hasSendResult())

        g.request(ClientFrame.newBuilder().setStreamStart(StreamStart.newBuilder().setConversationId(conv).setStreamId(2)))
        a.push(ServerFrame.BodyCase.STREAM_START)
        g.close()
        val died = a.push(ServerFrame.BodyCase.STREAM_CANCEL).streamCancel
        assertEquals(2, died.streamId)
        assertEquals(0, died.userId)
    }

    @Test
    fun `bots send blocks and members invoke only offered actions`() = orbitsTest {
        val t = team("alice")
        val agent = bot(t, "agent")
        val (a, _) = connect(t["alice"].token)
        val (g, _) = connect(agent.token)
        val conv = a.request(dm(t, agent.bot.user.id)).conversations.getConversations(0).id
        val blocks = listOf(
            Block.newBuilder().setButton(Button.newBuilder().setActionId("approve").setLabel("Approve").setValue("yes").setStyle(Button.Style.PRIMARY)).build(),
            Block.newBuilder().setSelect(Select.newBuilder().setActionId("size").setPlaceholder("Size")
                .addOptions(Select.Option.newBuilder().setLabel("Small").setValue("s"))
                .addOptions(Select.Option.newBuilder().setLabel("Large").setValue("l"))).build(),
        )
        assertEquals(Error.Code.FORBIDDEN, a.request(ClientFrame.newBuilder().setSend(send(conv, Content.newBuilder().setText("fake").addAllBlocks(blocks)))).error.code)
        val dup = Content.newBuilder().setText("dup").addAllBlocks(listOf(blocks[0], blocks[0]))
        assertEquals(Error.Code.INVALID, g.request(ClientFrame.newBuilder().setSend(send(conv, dup))).error.code)
        val seq = g.request(ClientFrame.newBuilder().setSend(send(conv, Content.newBuilder().setText("Deploy?").addAllBlocks(blocks)))).sendResult.seq

        fun action(id: String, value: String) = ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(conv)
            .setClientMsgId(ids.incrementAndGet()).setPlain(Plain.newBuilder().setAction(ActionInvoked.newBuilder().setTargetSeq(seq).setActionId(id).setValue(value))))
        assertEquals(Error.Code.INVALID, a.request(action("approve", "no")).error.code)
        assertEquals(Error.Code.INVALID, a.request(action("delete-everything", "yes")).error.code)
        assertTrue(a.request(action("size", "l")).hasSendResult())
        assertTrue(a.request(action("approve", "yes")).hasSendResult())
        var got = g.push(ServerFrame.BodyCase.EVENTS).events.getEvents(0)
        while (!got.plain.hasAction()) got = g.push(ServerFrame.BodyCase.EVENTS).events.getEvents(0)
        assertEquals("size", got.plain.action.actionId)
        assertEquals(t["alice"].user.id, got.senderId)

        // the bot replaces its buttons; the old action is no longer offered
        g.request(ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(conv).setClientMsgId(ids.incrementAndGet())
            .setPlain(Plain.newBuilder().setEdit(MessageEdited.newBuilder().setTargetSeq(seq).setContent(Content.newBuilder().setText("Deployed ✅"))))))
        assertEquals(Error.Code.INVALID, a.request(action("approve", "yes")).error.code)
    }

    @Test
    fun `webhooks deliver signed events and refuse private addresses by default`() {
        val received = LinkedBlockingQueue<Triple<String, String, String>>() // timestamp, signature, body
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/hook") { ex ->
                received.add(Triple(ex.requestHeaders.getFirst("X-Orbits-Timestamp"), ex.requestHeaders.getFirst("X-Orbits-Signature"),
                    ex.requestBody.readAllBytes().decodeToString()))
                ex.sendResponseHeaders(204, -1); ex.close()
            }
            start()
        }
        val url = "http://127.0.0.1:${server.address.port}/hook"
        try {
            orbitsTest {
                val t = team("alice")
                assertEquals(400, rest(HttpMethod.Post, "/v1/workspaces/${t.workspace.id}/bots", t["alice"].token,
                    CreateBot.newBuilder().setHandle("hooked").setWebhookUrl(url).build()).status.value)
            }
            orbitsTest(Settings(webhookAllowPrivate = true)) {
                val t = team("alice")
                val hooked = bot(t, "hooked", webhook = url)
                assertTrue(hooked.webhookSecret.isNotEmpty())
                val (a, _) = connect(t["alice"].token)
                val conv = a.request(dm(t, hooked.bot.user.id)).conversations.getConversations(0).id
                a.request(text(conv, "hi bot"))

                val (ts, sig, body) = assertNotNull(received.poll(5, TimeUnit.SECONDS))
                assertEquals("sha256=" + Webhooks.sign(hooked.webhookSecret, "$ts.$body"), sig)
                val frame = ServerFrame.newBuilder().also { jsonParser.merge(body, it) }.build()
                assertEquals("hi bot", frame.events.getEvents(0).plain.message.content.text)

                // the bot's own messages are not echoed back to it (over HTTP RPC, without a WebSocket)
                val rpc = rest(HttpMethod.Post, "/v1/rpc", hooked.token, text(conv, "hello human").setReqId(9).build())
                    .parse(ServerFrame.newBuilder()).build()
                assertEquals(9, rpc.reqId)
                assertTrue(rpc.hasSendResult())
                var seen = a.push(ServerFrame.BodyCase.EVENTS).events.getEvents(0)
                while (seen.senderId != hooked.bot.user.id) seen = a.push(ServerFrame.BodyCase.EVENTS).events.getEvents(0)
                assertEquals("hello human", seen.plain.message.content.text)
                val refused = rest(HttpMethod.Post, "/v1/rpc", hooked.token, ClientFrame.newBuilder()
                    .setStreamStart(StreamStart.newBuilder().setConversationId(conv).setStreamId(1)).build()).parse(ServerFrame.newBuilder())
                assertEquals(Error.Code.INVALID, refused.error.code)
                Thread.sleep(500)
                assertTrue(received.isEmpty())
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `mentioning a bot in a channel it is not in adds it, so it sees the mention`() = orbitsTest {
        val t = team("alice")
        val agent = bot(t, "agent")
        val (a, _) = connect(t["alice"].token)
        val (g, _) = connect(agent.token)
        val conv = a.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder()
            .setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.CHANNEL).setName("general"))).conversations.getConversations(0).id
        val mention = Content.newBuilder().setText("@Agent hi")
            .addMentions(me.startupme.orbits.proto.v1.Mention.newBuilder().setUserId(agent.bot.user.id).setOffset(0).setLength(6))
        assertTrue(a.request(ClientFrame.newBuilder().setSend(send(conv, mention))).hasSendResult())
        var got = g.push(ServerFrame.BodyCase.EVENTS).events.getEvents(0)
        while (!got.plain.hasMessage()) got = g.push(ServerFrame.BodyCase.EVENTS).events.getEvents(0)
        assertEquals("@Agent hi", got.plain.message.content.text)
    }

    @Test
    fun `fire and forget requests get no response`() = orbitsTest {
        val t = team("alice")
        val (a, _) = connect(t["alice"].token)
        a.fire(ClientFrame.newBuilder().setPing(me.startupme.orbits.proto.v1.Ping.getDefaultInstance()))
        val next = a.request(ClientFrame.newBuilder().setPing(me.startupme.orbits.proto.v1.Ping.getDefaultInstance()))
        assertEquals(ServerFrame.BodyCase.PONG, next.bodyCase) // the request() helper fails on an unexpected reqId 0 frame below
        assertTrue(a.pending().isEmpty())
    }
}
