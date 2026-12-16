package me.startupme.orbits

import com.sun.net.httpserver.HttpServer
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import me.startupme.orbits.db.Tables.OUTBOX
import me.startupme.orbits.proto.v1.BotCreated
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateBot
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.MessagePosted
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.WebhookDeliveries
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OutboxTest {
    @Test
    fun `jobs exist only if their transaction commits, survive a restart, and outlive a dead worker's lease`() = orbitsTest {
        val db = currentServices!!.db
        currentServices!!.outbox.close() // this test drives its own workers
        val ran = ConcurrentLinkedQueue<String>()
        fun worker() = Outbox(db).apply { handle(Outbox.Kind.MAIL) { job, _ -> ran.add(String(job.payload)); Outbox.Outcome.DONE } }

        assertFailsWith<IllegalStateException> {
            db.tx { dsl -> worker().enqueue(dsl, Outbox.Kind.MAIL, 0, "rolled back".toByteArray()); error("boom") }
        }
        val first = worker()
        first.enqueue(Outbox.Kind.MAIL, 0, "after restart".toByteArray())
        first.close() // stopped before it ran anything
        worker().drain()
        assertEquals(listOf("after restart"), ran.toList())

        // A worker took a job and died: the lease runs out and another one runs it.
        worker().enqueue(Outbox.Kind.MAIL, 0, "orphaned".toByteArray())
        db.tx { it.update(OUTBOX).set(OUTBOX.LOCKED_UNTIL, now() + 60_000).set(OUTBOX.ATTEMPTS, 1).execute() }
        worker().drain()
        assertEquals(listOf("after restart"), ran.toList()) // still leased
        db.tx { it.update(OUTBOX).set(OUTBOX.LOCKED_UNTIL, now() - 1).execute() }
        worker().drain()
        assertEquals(listOf("after restart", "orphaned"), ran.toList())
        assertEquals(0, db.tx { it.fetchCount(OUTBOX) })
    }

    @Test
    fun `a failing webhook is retried with backoff, and dropped and logged after the last attempt`() {
        val calls = AtomicInteger()
        val failing = AtomicInteger(1) // the first call fails
        val hook = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/hook") { ex ->
                ex.requestBody.readAllBytes(); calls.incrementAndGet()
                ex.sendResponseHeaders(if (failing.getAndDecrement() > 0) 500 else 204, -1); ex.close()
            }
            start()
        }
        try {
            orbitsTest(Settings(webhookAllowPrivate = true)) {
                val t = team("alice")
                val alice = t["alice"]
                val s = currentServices!!
                val bot = rest(HttpMethod.Post, "/v1/workspaces/${t.workspace.id}/bots", alice.token, CreateBot.newBuilder().setHandle("hooked")
                    .setWebhookUrl("http://127.0.0.1:${hook.address.port}/hook").build()).parse(BotCreated.newBuilder()).build()
                val conv = rest(HttpMethod.Post, "/v1/rpc", alice.token, ClientFrame.newBuilder().setReqId(1).setCreateConversation(CreateConversation.newBuilder()
                    .setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.GROUP).addMemberIds(bot.bot.user.id)).build())
                    .parse(ServerFrame.newBuilder()).conversations.getConversations(0).id
                suspend fun post(text: String) = rest(HttpMethod.Post, "/v1/rpc", alice.token, ClientFrame.newBuilder().setReqId(1).setSend(Send.newBuilder()
                    .setConversationId(conv).setClientMsgId(System.nanoTime()).setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder()
                    .setContent(Content.newBuilder().setText(text))))).build()).parse(ServerFrame.newBuilder())
                suspend fun log() = rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/bots/${bot.bot.user.id}/webhook-deliveries", alice.token)
                    .parse(WebhookDeliveries.newBuilder()).deliveriesList

                post("first")
                s.outbox.drain()
                assertEquals(1, calls.get())
                val waiting = s.db.tx { it.selectFrom(OUTBOX).fetchOne()!! }
                assertTrue(waiting.dueAt > now() + 1000) // backing off, not retried at once
                assertEquals("HTTP 500", waiting.lastError)
                s.db.tx { it.update(OUTBOX).set(OUTBOX.DUE_AT, 0L).execute() }
                s.outbox.drain()
                assertEquals(2, calls.get())
                assertEquals(listOf(true to 2), log().map { it.delivered to it.attempts })

                failing.set(100)
                post("second")
                s.outbox.drain() // the first attempt fails and backs off
                s.db.tx { it.update(OUTBOX).set(OUTBOX.ATTEMPTS, Outbox.Kind.WEBHOOK.maxAttempts - 1).set(OUTBOX.DUE_AT, 0L).execute() } // next is the last
                s.outbox.drain()
                val dropped = log().first()
                assertFalse(dropped.delivered)
                assertEquals(500 to Outbox.Kind.WEBHOOK.maxAttempts, dropped.httpStatus to dropped.attempts)
                assertEquals(0, s.db.tx { it.fetchCount(OUTBOX) })
            }
        } finally {
            hook.stop(0)
        }
    }

    @Test
    fun `backoff grows and caps at an hour`() {
        assertEquals(listOf(2_000L, 8_000L, 32_000L, 128_000L), (1..4).map(Outbox::backoff))
        assertEquals(3_600_000L, Outbox.backoff(30))
        assertEquals(listOf("a", "", "한글"), Outbox.unpack(Outbox.pack("a", "", "한글")))
    }
}
