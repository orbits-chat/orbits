package me.startupme.orbits

import com.google.protobuf.Message
import com.google.protobuf.util.JsonFormat
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.withTimeout
import me.startupme.orbits.proto.v1.Auth as AuthOp
import me.startupme.orbits.proto.v1.AuthResult
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.CreateInvite
import me.startupme.orbits.proto.v1.CreateWorkspace
import me.startupme.orbits.proto.v1.Invite
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.SignupRequest
import me.startupme.orbits.proto.v1.Workspace
import java.sql.DriverManager
import kotlin.test.assertEquals

/** Runs [block] against a fresh schema. Needs PostgreSQL at ORBITS_TEST_DB_URL (see scripts/test.sh). */
/** The running test's services, for hooks like Notifier.drain(). */
var currentServices: Services? = null

fun orbitsTest(settings: Settings = Settings(), dispatcher: PushDispatcher? = LoggingDispatcher(), block: suspend ApplicationTestBuilder.() -> Unit) {
    val url = System.getenv("ORBITS_TEST_DB_URL")
    DriverManager.getConnection(url, "orbits", "orbits").use {
        it.createStatement().execute("drop schema public cascade; create schema public")
    }
    Db.connect(url, "orbits", "orbits", poolSize = 5).use { db ->
        val services = Services(db, testStorage, settings, dispatcher)
        currentServices = services
        try {
            testApplication {
                application { module(services, null) }
                block()
            }
        } finally {
            services.outbox.close() // its worker must not outlive this test's database
        }
    }
}

/** Shared across tests; the bucket is created once (SeaweedFS may still be starting). */
val testStorage: Storage by lazy {
    Storage(StorageConfig(
        bucket = "orbits-test",
        accessKey = "orbits",
        secretKey = "orbits-secret-change-me",
        endpoint = System.getenv("ORBITS_TEST_S3_ENDPOINT"),
    )).also { it.ensureBucket(attempts = 60) }
}

val jsonParser: JsonFormat.Parser = JsonFormat.parser()
val jsonPrinter: JsonFormat.Printer = JsonFormat.printer()

/** JSON REST call. */
suspend fun ApplicationTestBuilder.rest(method: HttpMethod, path: String, token: String? = null, body: Message? = null): HttpResponse =
    client.request(path) {
        this.method = method
        header(HttpHeaders.Accept, "application/json")
        if (token != null) bearerAuth(token)
        if (body != null) {
            contentType(ContentType.Application.Json)
            setBody(jsonPrinter.print(body))
        }
    }

suspend fun <B : Message.Builder> HttpResponse.parse(builder: B): B {
    val text = bodyAsText()
    assertEquals(200, status.value, text)
    return builder.also { jsonParser.merge(text, it) }
}

suspend fun ApplicationTestBuilder.signupRaw(handle: String, invite: String = "", email: String = "$handle@example.com", displayName: String = "") =
    rest(HttpMethod.Post, "/v1/auth/signup", body = SignupRequest.newBuilder()
        .setHandle(handle).setDisplayName(displayName).setEmail(email).setPassword(PASSWORD).setDeviceName("test").setInviteCode(invite).build())

suspend fun ApplicationTestBuilder.signup(handle: String, invite: String = ""): AuthResult =
    signupRaw(handle, invite).parse(AuthResult.newBuilder()).build()

/** Every workspace has chosen the workspace agent long ago, so only the server switch matters. */
suspend fun optInWorkspaceAgent() { currentServices!!.db.tx { it.execute("update workspaces set agent_since = 1") } }

/** Everyone agreed to the current external answer provider. */
suspend fun agreeToExternalAnswers() { currentServices!!.db.tx { dsl ->
    dsl.execute("update users set external_answers = ?", answersProvider(dsl.fetchSingle("select llm_base_url from server_policy").get(0, String::class.java)))
} }

const val PASSWORD = "password123"

class Team(val workspace: Workspace, val users: Map<String, AuthResult>) {
    operator fun get(handle: String) = users.getValue(handle)
}

/** The first handle signs up first (server:admin), creates a workspace and invites the rest. */
suspend fun ApplicationTestBuilder.team(vararg handles: String): Team {
    val admin = signup(handles.first())
    val ws = rest(HttpMethod.Post, "/v1/workspaces", admin.token, CreateWorkspace.newBuilder().setName("team").build())
        .parse(Workspace.newBuilder()).build()
    val invite = invite(admin.token, ws.id)
    val users = mapOf(handles.first() to admin) + handles.drop(1).associateWith { signup(it, invite) }
    return Team(ws, users)
}

suspend fun ApplicationTestBuilder.invite(token: String, workspaceId: Long, maxUses: Int = 0): String =
    rest(HttpMethod.Post, "/v1/workspaces/$workspaceId/invites", token, CreateInvite.newBuilder().setMaxUses(maxUses).build())
        .parse(Invite.newBuilder()).code

/** A test WebSocket client that keeps pushes that arrive while waiting for a response. */
class Conn(private val ws: DefaultClientWebSocketSession, private val json: Boolean) {
    private var nextReqId = 1L
    private val pushes = ArrayDeque<ServerFrame>()

    suspend fun request(f: ClientFrame.Builder): ServerFrame {
        val id = nextReqId++
        val frame = f.setReqId(id).build()
        ws.send(if (json) Frame.Text(jsonPrinter.print(frame)) else Frame.Binary(true, frame.toByteArray()))
        while (true) {
            val r = receive()
            if (r.reqId == id) return r
            pushes.addLast(r)
        }
    }

    suspend fun push(): ServerFrame = pushes.removeFirstOrNull() ?: receive()

    /** Sends with req_id 0: the server answers nothing. */
    suspend fun fire(f: ClientFrame.Builder) {
        val frame = f.setReqId(0).build()
        ws.send(if (json) Frame.Text(jsonPrinter.print(frame)) else Frame.Binary(true, frame.toByteArray()))
    }

    /** Pushes received but not consumed yet. */
    fun pending(): List<ServerFrame> = pushes.toList()

    suspend fun close() = ws.close()

    /** Skips pushes of other kinds, e.g. echoes of the caller's own messages. */
    suspend fun push(kind: ServerFrame.BodyCase): ServerFrame {
        while (true) push().takeIf { it.bodyCase == kind }?.let { return it }
    }

    suspend fun receive(): ServerFrame = withTimeout(5_000) {
        when (val f = ws.incoming.receive()) {
            is Frame.Binary -> ServerFrame.parseFrom(f.readBytes())
            is Frame.Text -> ServerFrame.newBuilder().also { jsonParser.merge(f.readText(), it) }.build()
            else -> error("unexpected frame $f")
        }
    }

    /** The close frame the server sent, skipping anything before it. */
    suspend fun closeReason() = withTimeout(5_000) {
        ws.closeReason.await()
    }
}

suspend fun ApplicationTestBuilder.connect(token: String, json: Boolean = false, agentId: Long = 0, revision: Long = 0): Pair<Conn, ServerFrame> {
    val client = createClient { install(WebSockets) }
    val ws = client.webSocketSession("/v1/ws") { if (json) header("Sec-WebSocket-Protocol", JSON_SUBPROTOCOL) }
    val conn = Conn(ws, json)
    return conn to conn.request(ClientFrame.newBuilder().setAuth(AuthOp.newBuilder().setToken(token).setProtocolVersion(1).setAgentId(agentId).setAgentRevision(revision)))
}
