package me.startupme.orbits

import com.google.protobuf.util.JsonFormat
import io.ktor.server.routing.Route
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Conversations as ConversationList
import me.startupme.orbits.proto.v1.Error
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.Pong
import me.startupme.orbits.proto.v1.Ready
import me.startupme.orbits.proto.v1.ServerFrame
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.seconds

const val JSON_SUBPROTOCOL = "orbits.v1.json"

fun Route.gatewayRoutes(gateway: Gateway) {
    webSocket("/v1/ws", protocol = JSON_SUBPROTOCOL) { gateway.serve(this, Codec.Json) }
    webSocket("/v1/ws") { gateway.serve(this, Codec.Binary) }
}

/** Binary protobuf by default, canonical protobuf JSON in text frames for the json subprotocol (D3). */
sealed interface Codec {
    fun decode(frame: Frame): ClientFrame
    fun encode(frame: ServerFrame): Frame

    data object Binary : Codec {
        override fun decode(frame: Frame) =
            if (frame is Frame.Binary) ClientFrame.parseFrom(frame.readBytes()) else throw invalid("expected a binary frame")
        override fun encode(frame: ServerFrame) = Frame.Binary(true, frame.toByteArray())
    }

    data object Json : Codec {
        private val parser = JsonFormat.parser().ignoringUnknownFields()
        private val printer = JsonFormat.printer().omittingInsignificantWhitespace()
        override fun decode(frame: Frame) =
            if (frame is Frame.Text) ClientFrame.newBuilder().also { parser.merge(frame.readText(), it) }.build()
            else throw invalid("expected a text frame")
        override fun encode(frame: ServerFrame) = Frame.Text(printer.print(frame))
    }
}

class Gateway(
    private val auth: Auth,
    private val conversations: Conversations,
    private val timeline: Timeline,
    private val ephemeral: Ephemeral,
    private val streams: Streams,
    private val mls: Mls,
    private val hub: Hub,
    private val agents: AgentService,
) {
    private val log = LoggerFactory.getLogger(Gateway::class.java)

    suspend fun serve(ws: DefaultWebSocketServerSession, codec: Codec) {
        val first = withTimeoutOrNull(AUTH_TIMEOUT) { ws.incoming.receiveCatching().getOrNull() } ?: return
        val hello = runCatching { codec.decode(first) }.getOrNull()
        val principal = hello?.takeIf { it.hasAuth() }?.auth?.let {
            if (it.agentId != 0L) agents.authenticate(it.token, it.agentId, it.agentRevision)
            else auth.authenticate(it.token)
        }
        if (hello == null || principal == null) {
            ws.send(codec.encode(errorFrame(hello?.reqId ?: 0L, ApiError(Error.Code.UNAUTHENTICATED, "first frame must be a valid Auth"))))
            ws.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "unauthenticated"))
            return
        }

        val session = Session(principal)
        session.push(ServerFrame.newBuilder().setReqId(hello.reqId).setReady(
            Ready.newBuilder().setUser(principal.user).setDeviceId(principal.deviceId).setServerTime(now())
        ).build())
        hub.add(session)
        if (principal.user.isAgent) {
            // Close the race between credential verification and registering for revocation.
            if (agents.authenticate(hello.auth.token, principal.userId, principal.agentRevision, session) == null) {
                hub.remove(session)
                ws.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "agent revoked"))
                return
            }
        } else {
            mls.pendingWelcomes(principal).forEach { session.push(ServerFrame.newBuilder().setMlsWelcome(it).build()) }
            mls.pendingJoinRequests(principal).forEach { session.push(ServerFrame.newBuilder().setJoinRequested(it).build()) }
        }
        val writer = ws.launch {
            for (frame in session.out) ws.send(frame.encode(codec))
            ws.close(session.closeReason ?: CloseReason(CloseReason.Codes.NORMAL, ""))
        }
        var pendingRead: Job? = null
        val connected = now()
        try {
            for (raw in ws.incoming) {
                val request = try {
                    codec.decode(raw)
                } catch (e: Exception) {
                    session.push(errorFrame(0, invalid("malformed frame")))
                    continue
                }
                // Only sends may overtake a read. Bound in-flight work to one read per socket.
                if (!request.hasSend()) pendingRead?.join()
                if (request.hasMarkRead() && request.markRead.threadRootSeq == 0L) {
                    pendingRead = ws.launch(start = CoroutineStart.UNDISPATCHED) {
                        val result = handle(session, request)
                        if (request.reqId != 0L) session.push(result)
                    }
                    continue
                }
                val response = handle(session, request)
                if (request.reqId != 0L) session.push(response) // req_id 0: fire and forget (D3)
            }
        } catch (e: java.io.IOException) {
            // A sleeping laptop or a changed network. The device says which one keeps losing its connection.
            log.info("connection lost: device={} after={}s {}", principal.deviceId, (now() - connected) / 1000, e.message)
        } finally {
            hub.remove(session)
            streams.closed(session)
            writer.cancel()
        }
    }

    /** POST /v1/rpc: one request without a WebSocket, for HTTP-only bots. Ops that need a live connection are refused. */
    suspend fun handleHttp(p: Principal, f: ClientFrame): ServerFrame {
        if (f.opCase in CONNECTION_OPS) {
            return errorFrame(f.reqId, invalid("${f.opCase} needs a WebSocket"))
        }
        return handle(Session(p), f) // a detached session: never registered in the hub
    }

    private suspend fun handle(session: Session, f: ClientFrame): ServerFrame {
        val p = session.principal
        val out = ServerFrame.newBuilder().setReqId(f.reqId)
        try {
            if (f.opCase != ClientFrame.OpCase.AUTH) auth.limits.check(p.userId, f.opCase)
            if (session.closeReason != null) throw unauthenticated("session closed")
            if (p.user.isAgent && f.opCase !in AGENT_OPS) throw forbidden("operation unavailable to agents")
            when (f.opCase) {
                ClientFrame.OpCase.SEND -> {
                    conversations.addMentionedBots(p, f.send)
                    out.sendResult = timeline.send(p, f.send)
                }
                ClientFrame.OpCase.SYNC -> out.events = timeline.sync(p, f.sync)
                ClientFrame.OpCase.GET_HISTORY -> out.events = timeline.history(p, f.getHistory)
                ClientFrame.OpCase.CREATE_CONVERSATION -> out.conversations =
                    ConversationList.newBuilder().addConversations(conversations.create(p, f.createConversation)).build()
                ClientFrame.OpCase.LIST_CONVERSATIONS -> out.conversations = conversations.list(p, f.listConversations)
                ClientFrame.OpCase.LIST_CONVERSATION_MEMBERS -> out.conversationMembers = conversations.members(p, f.listConversationMembers)
                ClientFrame.OpCase.ADD_MEMBERS -> out.conversations = one(conversations.addMembers(p, f.addMembers))
                ClientFrame.OpCase.REMOVE_MEMBER -> {
                    conversations.removeMember(p, f.removeMember)
                    out.ok = Ok.getDefaultInstance()
                }
                ClientFrame.OpCase.UPDATE_CONVERSATION -> out.conversations = one(conversations.update(p, f.updateConversation))
                ClientFrame.OpCase.SET_MESSAGE_STYLE -> out.conversations = one(conversations.setMessageStyle(p, f.setMessageStyle))
                ClientFrame.OpCase.DELETE_CONVERSATION -> {
                    conversations.delete(p, f.deleteConversation)
                    out.ok = Ok.getDefaultInstance()
                }
                ClientFrame.OpCase.LIST_CHANNELS -> out.conversations =
                    ConversationList.newBuilder().addAllConversations(conversations.listChannels(p, f.listChannels)).build()
                ClientFrame.OpCase.JOIN_CHANNEL -> out.conversations = one(conversations.join(p, f.joinChannel))
                ClientFrame.OpCase.GET_THREAD -> out.events = timeline.thread(p, f.getThread)
                ClientFrame.OpCase.MARK_READ -> {
                    conversations.markRead(p, f.markRead)
                    out.ok = Ok.getDefaultInstance()
                }
                ClientFrame.OpCase.TYPING -> {
                    ephemeral.typing(p, f.typing)
                    out.ok = Ok.getDefaultInstance()
                }
                ClientFrame.OpCase.SET_PRESENCE -> {
                    ephemeral.setPresence(session, f.setPresence)
                    out.ok = Ok.getDefaultInstance()
                }
                ClientFrame.OpCase.SUBSCRIBE_PRESENCE -> out.presences = ephemeral.subscribe(session, f.subscribePresence)
                ClientFrame.OpCase.AGENT_ACTION -> {
                    val result = streams.actions.run(p, f.agentAction)
                    if (result == null) out.ok = Ok.getDefaultInstance() else out.sendResult = result
                }
                ClientFrame.OpCase.STREAM_START -> {
                    streams.start(session, f.streamStart)
                    out.ok = Ok.getDefaultInstance()
                }
                ClientFrame.OpCase.STREAM_DELTA -> {
                    streams.delta(session, f.streamDelta)
                    out.ok = Ok.getDefaultInstance()
                }
                ClientFrame.OpCase.STREAM_END -> out.sendResult = streams.end(session, f.streamEnd)
                ClientFrame.OpCase.STREAM_CANCEL -> {
                    streams.cancel(p, f.streamCancel)
                    out.ok = Ok.getDefaultInstance()
                }
                ClientFrame.OpCase.UPLOAD_KEY_PACKAGES -> {
                    mls.upload(p, f.uploadKeyPackages)
                    out.ok = Ok.getDefaultInstance()
                }
                ClientFrame.OpCase.CLAIM_KEY_PACKAGES -> out.keyPackages = mls.claim(p, f.claimKeyPackages)
                ClientFrame.OpCase.LIST_USER_DEVICES -> out.userDevices = mls.devices(p, f.listUserDevices)
                ClientFrame.OpCase.PUBLISH_IDENTITY_KEY -> { mls.publishIdentityKey(p, f.publishIdentityKey); out.ok = Ok.getDefaultInstance() }
                ClientFrame.OpCase.REQUEST_JOIN -> { mls.requestJoin(p, f.requestJoin); out.ok = Ok.getDefaultInstance() }
                ClientFrame.OpCase.SUBMIT_COMMIT -> out.sendResult = timeline.commit(p, f.submitCommit)
                ClientFrame.OpCase.ACK_WELCOMES -> {
                    mls.ack(p, f.ackWelcomes)
                    out.ok = Ok.getDefaultInstance()
                }
                ClientFrame.OpCase.REDACT -> {
                    timeline.redact(p, f.redact)
                    out.ok = Ok.getDefaultInstance()
                }
                ClientFrame.OpCase.PING -> out.pong = Pong.getDefaultInstance()
                ClientFrame.OpCase.AUTH -> throw invalid("already authenticated")
                else -> throw invalid("${f.opCase} is not supported yet")
            }
        } catch (e: ApiError) {
            return errorFrame(f.reqId, e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("request {} failed", f.opCase, e)
            return errorFrame(f.reqId, ApiError(Error.Code.INTERNAL, "internal error"))
        }
        return out.build()
    }

    private fun one(c: me.startupme.orbits.proto.v1.Conversation) = ConversationList.newBuilder().addConversations(c).build()

    private fun errorFrame(reqId: Long, e: ApiError): ServerFrame =
        ServerFrame.newBuilder().setReqId(reqId).setError(e.toProto()).build()

    private companion object {
        val AUTH_TIMEOUT = 10.seconds
        val AGENT_OPS = setOf(
            ClientFrame.OpCase.PING, ClientFrame.OpCase.LIST_CONVERSATIONS, ClientFrame.OpCase.GET_HISTORY,
            ClientFrame.OpCase.GET_THREAD, ClientFrame.OpCase.TYPING, ClientFrame.OpCase.STREAM_START,
            ClientFrame.OpCase.STREAM_DELTA, ClientFrame.OpCase.STREAM_END, ClientFrame.OpCase.AGENT_ACTION,
        )
        val CONNECTION_OPS = setOf(
            ClientFrame.OpCase.AUTH, ClientFrame.OpCase.SET_PRESENCE, ClientFrame.OpCase.SUBSCRIBE_PRESENCE, ClientFrame.OpCase.AGENT_ACTION,
            ClientFrame.OpCase.STREAM_START, ClientFrame.OpCase.STREAM_DELTA, ClientFrame.OpCase.STREAM_END,
        )
    }
}
