package me.startupme.orbits

import com.sun.net.httpserver.HttpServer
import io.ktor.http.HttpMethod
import me.startupme.orbits.proto.v1.CreateWorkspace
import me.startupme.orbits.proto.v1.Me
import me.startupme.orbits.proto.v1.SendFeedback
import me.startupme.orbits.proto.v1.Workspace
import java.net.InetSocketAddress
import java.sql.DriverManager
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FeedbackTest {
    private fun feedback(text: String, workspaceId: Long = 0) =
        SendFeedback.newBuilder().setText(text).setWorkspaceId(workspaceId).setClient("web").setClientVersion("0.6.0").build()

    @Test
    fun `off without a URL`() = orbitsTest {
        val t = team("alice")
        assertFalse(rest(HttpMethod.Get, "/v1/me", t["alice"].token).parse(Me.newBuilder()).feedbackEnabled)
        assertEquals(404, rest(HttpMethod.Post, "/v1/feedback", t["alice"].token, feedback("hi")).status.value)
    }

    @Test
    fun `feedback omits identity and retries with the same random receipt on 5xx`() {
        val received = LinkedBlockingQueue<Pair<String, String>>() // authorization, body
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/vocs") { ex ->
                val body = ex.requestBody.readAllBytes().decodeToString()
                received.add(ex.requestHeaders.getFirst("Authorization") to body)
                if (calls.incrementAndGet() == 1) { ex.sendResponseHeaders(503, -1); ex.close(); return@createContext }
                ex.sendResponseHeaders(201, -1); ex.close()
            }
            start()
        }
        try {
            orbitsTest(Settings(feedbackUrl = "http://127.0.0.1:${server.address.port}/vocs", feedbackToken = "intake-1")) {
                val t = team("alice", "bob")
                val alice = t["alice"].token
                assertTrue(rest(HttpMethod.Get, "/v1/me", alice).parse(Me.newBuilder()).feedbackEnabled)
                assertEquals(401, rest(HttpMethod.Post, "/v1/feedback", null, feedback("anonymous")).status.value)
                assertEquals(400, rest(HttpMethod.Post, "/v1/feedback", alice, feedback("   ")).status.value)
                assertEquals(400, rest(HttpMethod.Post, "/v1/feedback", alice, feedback("x".repeat(5001))).status.value)
                assertEquals(200, rest(HttpMethod.Post, "/v1/feedback", alice, feedback("다크 모드 주세요", t.workspace.id)).status.value)

                // the first attempt met a 503; the retry is due after its backoff
                currentServices!!.outbox.drain()
                DriverManager.getConnection(System.getenv("ORBITS_TEST_DB_URL"), "orbits", "orbits").use {
                    it.createStatement().execute("update outbox set due_at = 0")
                }
                currentServices!!.outbox.drain()
                val (authorization, body) = assertNotNull(received.poll(5, TimeUnit.SECONDS))
                assertEquals("Bearer intake-1", authorization)
                assertTrue("\"text\":\"다크 모드 주세요\"" in body, body)
                assertEquals(authorization to body, received.poll(5, TimeUnit.SECONDS))
                for (key in listOf("author_handle", "author_name", "user_id", "workspace", "server", "alice")) assertFalse(key in body, body)
                assertTrue("\"client\":\"web\"" in body && "\"version\":\"0.6.0\"" in body, body)
                DriverManager.getConnection(System.getenv("ORBITS_TEST_DB_URL"), "orbits", "orbits").use {
                    val rs = it.createStatement().executeQuery("select receipt_id from feedback where relayed_at is not null and user_id is null and workspace_id is null")
                    assertTrue(rs.next())
                    val receipt = java.util.UUID.fromString(rs.getString(1))
                    assertEquals(4, receipt.version())
                    assertTrue(receipt.toString() in body)
                    assertFalse(rs.next())
                }

                // a workspace the sender is not in is not recorded; five in a row, then the per-user limit
                val elsewhere = rest(HttpMethod.Post, "/v1/workspaces", alice, CreateWorkspace.newBuilder().setName("other").build())
                    .parse(Workspace.newBuilder()).build().id
                assertEquals(200, rest(HttpMethod.Post, "/v1/feedback", t["bob"].token, feedback("from elsewhere", elsewhere)).status.value)
                currentServices!!.outbox.drain()
                val (_, other) = assertNotNull(received.poll(5, TimeUnit.SECONDS))
                assertFalse("workspace" in other || "bob" in other)
                repeat(4) { assertEquals(200, rest(HttpMethod.Post, "/v1/feedback", t["bob"].token, feedback("more $it")).status.value) }
                assertEquals(429, rest(HttpMethod.Post, "/v1/feedback", t["bob"].token, feedback("too many")).status.value)
            }
        } finally {
            server.stop(0)
        }
    }
}
