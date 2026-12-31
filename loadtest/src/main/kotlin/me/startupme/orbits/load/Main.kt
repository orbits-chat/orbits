package me.startupme.orbits.load

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.startupme.orbits.proto.v1.Auth
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.ListConversations
import me.startupme.orbits.proto.v1.MarkRead
import me.startupme.orbits.proto.v1.MessagePosted
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.SubscribePresence
import me.startupme.orbits.proto.v1.Typing
import org.HdrHistogram.Histogram
import org.HdrHistogram.Recorder
import java.sql.DriverManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ln
import kotlin.random.Random

/**
 * Seeds N users straight into PostgreSQL (one workspace, a DM per pair, groups, one big channel), then opens
 * N WebSockets and runs a steady messaging load. Reports ack and end-to-end delivery latency.
 */
data class Config(
    val users: Int,
    val rampSeconds: Int,
    val steadySeconds: Int,
    val warmupSeconds: Int,
    val seed: Long?,
    val messageIntervalSeconds: Double, // mean time between a user's messages (exponential)
    val readDebounceSeconds: Int,       // a user marks a conversation read at most this often
    val announceIntervalSeconds: Double,// user 1 posts to the big channel this often
    val groupSize: Int,
    val channelSize: Int,
    val wsUrl: String,
    val dbUrl: String,
    val dbUser: String,
    val dbPassword: String,
) {
    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()) = Config(
            users = env["USERS"]?.toInt() ?: 10_000,
            rampSeconds = env["RAMP_SECONDS"]?.toInt() ?: 60,
            steadySeconds = env["STEADY_SECONDS"]?.toInt() ?: 180,
            warmupSeconds = env["WARMUP_SECONDS"]?.toInt()?.also { require(it >= 0) } ?: 0,
            seed = env["LOAD_SEED"]?.toLong(),
            messageIntervalSeconds = env["MESSAGE_INTERVAL_SECONDS"]?.toDouble() ?: 30.0,
            readDebounceSeconds = env["READ_DEBOUNCE_SECONDS"]?.toInt() ?: 10,
            announceIntervalSeconds = env["ANNOUNCE_INTERVAL_SECONDS"]?.toDouble() ?: 2.0,
            groupSize = env["GROUP_SIZE"]?.toInt() ?: 50,
            channelSize = env["CHANNEL_SIZE"]?.toInt() ?: 1000,
            wsUrl = env["WS_URL"] ?: "ws://orbits:8080/v1/ws",
            dbUrl = env["DB_URL"] ?: "jdbc:postgresql://postgres:5432/orbits",
            dbUser = env["DB_USER"] ?: "orbits",
            dbPassword = env["DB_PASSWORD"] ?: "orbits",
        )
    }
}

class Metric(val name: String) {
    private val recorder = Recorder(3)
    val total = Histogram(3)
    private var interval: Histogram? = null

    fun record(ms: Long) = recorder.recordValue(ms.coerceAtLeast(0))

    /** Moves the samples since the last call into the total; returns them. */
    fun roll(): Histogram = recorder.getIntervalHistogram(interval).also { interval = it; total.add(it) }
}

fun Histogram.summary() =
    if (totalCount == 0L) "-" else "n=$totalCount p50=${getValueAtPercentile(50.0)} p90=${getValueAtPercentile(90.0)} " +
        "p99=${getValueAtPercentile(99.0)} p99.9=${getValueAtPercentile(99.9)} max=$maxValue ms"

class Stats {
    val connect = Metric("connect+auth")
    val ack = Metric("send ack")
    val delivery = Metric("delivery")
    val warmAck = Metric("warmup ack")
    val warmDelivery = Metric("warmup delivery")
    val connected = AtomicLong()
    val ready = AtomicLong()
    val connectFailed = AtomicLong()
    val dropped = AtomicLong()
    val sendErrors = AtomicLong()
    val pushes = ConcurrentHashMap<String, AtomicLong>()
    val errors = ConcurrentHashMap<String, AtomicLong>()

    fun count(map: ConcurrentHashMap<String, AtomicLong>, key: String) = map.computeIfAbsent(key) { AtomicLong() }.incrementAndGet()
}

fun main() = runBlocking {
    val cfg = Config.fromEnv()
    require(cfg.users % 2 == 0) { "USERS must be even (a DM per pair)" }
    seed(cfg)

    val stats = Stats()
    val client = HttpClient(CIO) {
        install(WebSockets)
        engine {
            maxConnectionsCount = cfg.users + 100
            endpoint.maxConnectionsPerRoute = cfg.users + 100
            endpoint.connectTimeout = 30_000
        }
    }
    val start = System.currentTimeMillis()
    val trafficStart = start + cfg.rampSeconds * 1000L + 5_000
    val steadyStart = trafficStart + cfg.warmupSeconds * 1000L
    val end = steadyStart + cfg.steadySeconds * 1000L
    println("ramp ${cfg.users} connections over ${cfg.rampSeconds}s, warmup ${cfg.warmupSeconds}s, then ${cfg.steadySeconds}s steady load, seed=${cfg.seed}")

    val reporter = launch {
        while (isActive) {
            delay(10_000)
            val t = (System.currentTimeMillis() - start) / 1000
            val ack = stats.ack.roll()
            val del = stats.delivery.roll()
            stats.connect.roll()
            println("[t=${t}s] connected=${stats.connected} ready=${stats.ready} connectFailed=${stats.connectFailed} " +
                "dropped=${stats.dropped} sendErrors=${stats.sendErrors} | sends ${ack.totalCount / 10}/s ack p50=${ack.getValueAtPercentile(50.0)} " +
                "p99=${ack.getValueAtPercentile(99.0)} | deliveries ${del.totalCount / 10}/s p50=${del.getValueAtPercentile(50.0)} p99=${del.getValueAtPercentile(99.0)} ms")
        }
    }

    val users = (1..cfg.users).map { i ->
        launch(Dispatchers.Default) {
            delay((i - 1).toLong() * cfg.rampSeconds * 1000 / cfg.users)
            runUser(i, cfg, client, stats, trafficStart, steadyStart, end)
        }
    }
    // Sessions end ~5s after `end`; do not wait on slow close handshakes beyond that.
    withTimeoutOrNull(end - System.currentTimeMillis() + 15_000) { users.joinAll() }
    users.forEach { it.cancel() }
    reporter.cancel()
    listOf(stats.connect, stats.ack, stats.delivery, stats.warmAck, stats.warmDelivery).forEach { it.roll() }
    if (cfg.warmupSeconds > 0) {
        println("warmup ack        : ${stats.warmAck.total.summary()}")
        println("warmup delivery   : ${stats.warmDelivery.total.summary()}")
    }

    println("\n==== result: ${cfg.users} users, ${cfg.steadySeconds}s steady, mean message interval ${cfg.messageIntervalSeconds}s ====")
    println("connected=${stats.connected} connectFailed=${stats.connectFailed} dropped=${stats.dropped} sendErrors=${stats.sendErrors}")
    println("connect+auth+list : ${stats.connect.total.summary()}")
    println("send ack          : ${stats.ack.total.summary()}")
    println("delivery (e2e)    : ${stats.delivery.total.summary()}")
    println("pushes received   : ${stats.pushes.entries.sortedBy { it.key }.joinToString { "${it.key}=${it.value}" }}")
    if (stats.errors.isNotEmpty()) println("errors            : ${stats.errors}")
    client.close()
}

suspend fun runUser(i: Int, cfg: Config, client: HttpClient, stats: Stats, trafficStart: Long, steadyStart: Long, end: Long) {
    val random = cfg.seed?.let { Random(it + i) } ?: Random.Default
    val started = System.currentTimeMillis()
    var connected = false
    try {
        client.webSocket(cfg.wsUrl) {
            val reqId = AtomicLong()
            val pending = ConcurrentHashMap<Long, CompletableDeferred<ServerFrame>>()
            val lastRead = ConcurrentHashMap<Long, Long>()
            var me = 0L

            suspend fun fire(f: ClientFrame.Builder) = send(Frame.Binary(true, f.setReqId(reqId.incrementAndGet()).build().toByteArray()))
            suspend fun request(f: ClientFrame.Builder): ServerFrame {
                val id = reqId.incrementAndGet()
                val d = CompletableDeferred<ServerFrame>()
                pending[id] = d
                send(Frame.Binary(true, f.setReqId(id).build().toByteArray()))
                return withTimeout(30_000) { d.await() }
            }

            val reader = launch {
                for (frame in incoming) {
                    if (frame !is Frame.Binary) continue
                    val f = ServerFrame.parseFrom(frame.readBytes())
                    if (f.reqId != 0L) { pending.remove(f.reqId)?.complete(f); continue }
                    stats.count(stats.pushes, f.bodyCase.name)
                    if (!f.hasEvents()) continue
                    val now = System.currentTimeMillis()
                    for (ev in f.events.eventsList) {
                        if (ev.senderId == me || !ev.plain.hasMessage()) continue
                        ev.plain.message.content.text.toLongOrNull()?.let { sent ->
                            (if (sent < steadyStart) stats.warmDelivery else stats.delivery).record(now - sent)
                        }
                        if (now - (lastRead[ev.conversationId] ?: 0) > cfg.readDebounceSeconds * 1000L) {
                            lastRead[ev.conversationId] = now
                            fire(ClientFrame.newBuilder().setMarkRead(MarkRead.newBuilder().setConversationId(ev.conversationId).setSeq(ev.seq)))
                        }
                    }
                }
            }

            val ready = request(ClientFrame.newBuilder().setAuth(Auth.newBuilder().setToken("load-token-load$i").setProtocolVersion(1)))
            if (!ready.hasReady()) { stats.count(stats.errors, "auth: ${ready.error.message}"); stats.connectFailed.incrementAndGet(); return@webSocket }
            me = ready.ready.user.id
            connected = true
            stats.connected.incrementAndGet()
            val convs = request(ClientFrame.newBuilder().setListConversations(ListConversations.getDefaultInstance())).conversations.conversationsList
            stats.connect.record(System.currentTimeMillis() - started)
            convs.firstOrNull { it.kind == Conversation.Kind.GROUP }?.let { g ->
                request(ClientFrame.newBuilder().setSubscribePresence(SubscribePresence.newBuilder().addAllUserIds(g.memberIdsList.filter { it != me })))
            }
            stats.ready.incrementAndGet()

            val announcer = i == 1
            val targets = if (announcer) convs.filter { it.kind == Conversation.Kind.CHANNEL } else convs.filter { it.kind != Conversation.Kind.CHANNEL }
            delay((trafficStart - System.currentTimeMillis()).coerceAtLeast(0))
            while (System.currentTimeMillis() < end) {
                val mean = if (announcer) cfg.announceIntervalSeconds else cfg.messageIntervalSeconds
                delay((-ln(1 - random.nextDouble()) * mean * 1000).toLong()) // exponential inter-arrival
                if (System.currentTimeMillis() >= end) break
                val target = targets.random(random).id
                if (random.nextDouble() < 0.3) fire(ClientFrame.newBuilder().setTyping(Typing.newBuilder().setConversationId(target).setKind(Typing.Kind.TYPING)))
                val sentAt = System.currentTimeMillis()
                val r = request(ClientFrame.newBuilder().setSend(Send.newBuilder()
                    .setConversationId(target).setClientMsgId(Random.nextLong())
                    .setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText(sentAt.toString()))))))
                if (r.hasSendResult()) (if (sentAt < steadyStart) stats.warmAck else stats.ack).record(System.currentTimeMillis() - sentAt)
                else { stats.sendErrors.incrementAndGet(); stats.count(stats.errors, "send: ${r.error.code}") }
            }
            delay(5_000) // let in-flight deliveries arrive
            close(CloseReason(CloseReason.Codes.NORMAL, "done"))
            withTimeoutOrNull(5_000) { reader.join() }
            reader.cancel()
        }
        if (connected && System.currentTimeMillis() < end) stats.dropped.incrementAndGet()
    } catch (e: Exception) {
        if (e is CancellationException && System.currentTimeMillis() >= end) return // cleanup after the measured window
        if (connected) stats.dropped.incrementAndGet() else stats.connectFailed.incrementAndGet()
        stats.count(stats.errors, "${if (connected) "after connect" else "connect"}: ${e::class.simpleName}: ${e.message?.take(80)}")
    }
}

/** Idempotent: does nothing if the load users exist. */
fun seed(cfg: Config) {
    DriverManager.getConnection(cfg.dbUrl, cfg.dbUser, cfg.dbPassword).use { c ->
        c.autoCommit = false
        c.createStatement().use { st ->
            if (st.executeQuery("select 1 from users where handle = 'load1'").next()) { println("already seeded"); return }
            val t0 = System.currentTimeMillis()
            val n = cfg.users
            val now = t0
            val idx = "substr(u.handle, 5)::int" // handle is 'load<i>'
            st.execute("insert into users (handle, email, display_name, created_at) select 'load'||i, 'load'||i||'@example.com', 'Load '||i, $now from generate_series(1, $n) i")
            st.execute("insert into workspaces (name, created_by, created_at) select 'load', id, $now from users where handle = 'load1'")
            val ws = st.executeQuery("select max(id) from workspaces where name = 'load'").let { it.next(); it.getLong(1) }
            st.execute("insert into workspace_members (workspace_id, user_id, joined_at) select $ws, id, $now from users where handle like 'load%'")
            st.execute("insert into workspace_grants (workspace_id, user_id, scope) select $ws, id, 'channels:create' from users where handle like 'load%'")
            st.execute("insert into devices (user_id, name, created_at) select id, 'load', $now from users where handle like 'load%'")
            st.execute("""insert into sessions (token_hash, user_id, device_id, created_at, last_used_at)
                select encode(sha256(convert_to('load-token-' || u.handle, 'UTF8')), 'hex'), u.id, d.id, $now, $now
                from users u join devices d on d.user_id = u.id where u.handle like 'load%'""")
            st.execute("insert into conversations (workspace_id, kind, name, e2ee, created_at) select $ws, 1, 'dm-'||k, false, $now from generate_series(0, ${n / 2 - 1}) k")
            st.execute("insert into conversations (workspace_id, kind, name, e2ee, created_at) select $ws, 2, 'group-'||g, false, $now from generate_series(0, ${(n - 1) / cfg.groupSize}) g")
            st.execute("insert into conversations (workspace_id, kind, name, e2ee, created_at) values ($ws, 3, 'all-hands', false, $now)")
            st.execute("""insert into members (conversation_id, user_id, joined_at)
                select c.id, u.id, $now from users u join conversations c on c.workspace_id = $ws and c.name = 'dm-' || (($idx - 1) / 2)
                where u.handle like 'load%'""")
            st.execute("""insert into members (conversation_id, user_id, joined_at)
                select c.id, u.id, $now from users u join conversations c on c.workspace_id = $ws and c.name = 'group-' || (($idx - 1) / ${cfg.groupSize})
                where u.handle like 'load%'""")
            st.execute("""insert into members (conversation_id, user_id, joined_at)
                select c.id, u.id, $now from users u join conversations c on c.workspace_id = $ws and c.name = 'all-hands'
                where u.handle like 'load%' and $idx <= ${cfg.channelSize}""")
            c.commit()
            println("seeded $n users in ${System.currentTimeMillis() - t0} ms")
        }
    }
}
