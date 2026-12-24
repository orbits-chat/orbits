package me.startupme.orbits

import com.google.protobuf.ByteString
import io.ktor.http.HttpMethod
import io.ktor.server.testing.ApplicationTestBuilder
import me.startupme.orbits.db.tables.records.PushRegistrationsRecord
import me.startupme.orbits.proto.v1.AuthResult
import me.startupme.orbits.proto.v1.BadgeMode
import me.startupme.orbits.proto.v1.Block
import me.startupme.orbits.proto.v1.BotCreated
import me.startupme.orbits.proto.v1.Button
import me.startupme.orbits.proto.v1.Ciphertext
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateBot
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.DoNotDisturb
import me.startupme.orbits.proto.v1.ListConversations
import me.startupme.orbits.proto.v1.LoginRequest
import me.startupme.orbits.proto.v1.MarkRead
import me.startupme.orbits.proto.v1.Mention
import me.startupme.orbits.proto.v1.MessageDeleted
import me.startupme.orbits.proto.v1.MessageEdited
import me.startupme.orbits.proto.v1.MessagePosted
import me.startupme.orbits.proto.v1.MlsCommit
import me.startupme.orbits.proto.v1.NotificationLevel
import me.startupme.orbits.proto.v1.NotificationSettings
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.PresenceStatus
import me.startupme.orbits.proto.v1.PushPayload.Kind
import me.startupme.orbits.proto.v1.PushPayload
import me.startupme.orbits.proto.v1.PushRegistration
import me.startupme.orbits.proto.v1.Reaction
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.ServerPolicy
import me.startupme.orbits.proto.v1.SetPresence
import me.startupme.orbits.proto.v1.SetScopes
import me.startupme.orbits.proto.v1.SubmitCommit
import me.startupme.orbits.proto.v1.UpdateNotificationSettings
import java.sql.DriverManager
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** P1 step 2: who gets which push (docs/notifications.md). Senders are faked; step 3 sends for real. */
class NotifierTest {
    private val ids = AtomicLong(60_000)

    class Recorder : PushDispatcher {
        private val sent = ConcurrentLinkedQueue<Triple<Long, Long, PushPayload>>() // user, device, payload
        override suspend fun deliver(reg: PushRegistrationsRecord, payload: PushPayload): PushDelivery.Result {
            sent.add(Triple(reg.userId, reg.deviceId, payload))
            return PushDelivery.Result.OK
        }
        /** Everything sent since the last call, after queued decisions finished: per user, their devices and the payload. */
        suspend fun take(): List<Pair<Set<Long>, PushPayload>> {
            currentServices!!.notifier.drain()
            return generateSequence { sent.poll() }.toList().groupBy({ it.first to it.third }, { it.second })
                .map { (key, devices) -> devices.toSet() to key.second }
        }
    }

    private val settings = Settings(webhookAllowPrivate = true) // fake push endpoints without DNS

    private suspend fun ApplicationTestBuilder.registerPush(who: AuthResult) =
        rest(HttpMethod.Put, "/v1/devices/current/push", who.token, PushRegistration.newBuilder().setChannel(PushRegistration.Channel.WEB_PUSH)
            .setAddress("https://push.example.invalid/${who.deviceId}").build()).parse(Ok.newBuilder())

    /** Over HTTP, so the sender has no WebSocket and stays "inactive" (i.e. can receive pushes). */
    private suspend fun ApplicationTestBuilder.rpc(who: AuthResult, f: ClientFrame.Builder) =
        rest(HttpMethod.Post, "/v1/rpc", who.token, f.setReqId(1).build()).parse(ServerFrame.newBuilder()).build()

    private fun create(t: Team, kind: Conversation.Kind, members: List<Long>, name: String = "", e2ee: Boolean = false) = ClientFrame.newBuilder()
        .setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id).setKind(kind).addAllMemberIds(members).setName(name).setE2Ee(e2ee))

    private fun post(conv: Long, text: String, thread: Long = 0, mentions: List<Mention> = emptyList(), blocks: List<Block> = emptyList()) = ClientFrame.newBuilder().setSend(
        Send.newBuilder().setConversationId(conv).setClientMsgId(ids.incrementAndGet()).setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder()
            .setThreadRootSeq(thread).setContent(Content.newBuilder().setText(text).addAllMentions(mentions).addAllBlocks(blocks)))))

    private fun mention(user: Long) = Mention.newBuilder().setUserId(user).setOffset(0).setLength(1).build()

    @Test
    fun `DMs are one per pair, and message pushes wait and are dropped if read meanwhile`() {
        val rec = Recorder()
        orbitsTest(Settings(webhookAllowPrivate = true, pushDelaySeconds = 60), rec) {
            val t = team("alice", "bob")
            val (alice, bob) = t["alice"] to t["bob"]
            registerPush(bob)
            val dm = rpc(alice, create(t, Conversation.Kind.DM, listOf(bob.user.id))).conversations.getConversations(0).id
            assertEquals(dm, rpc(bob, create(t, Conversation.Kind.DM, listOf(alice.user.id))).conversations.getConversations(0).id) // the same DM
            val secret = rpc(alice, create(t, Conversation.Kind.DM, listOf(bob.user.id), e2ee = true)).conversations.getConversations(0).id
            assertTrue(secret != dm) // E2EE is a separate DM

            val s = currentServices!!
            suspend fun due() { s.outbox.drain(); s.db.tx { it.update(me.startupme.orbits.db.Tables.OUTBOX).set(me.startupme.orbits.db.Tables.OUTBOX.DUE_AT, 0L).execute() } }
            val first = rpc(alice, post(dm, "lunch?")).sendResult.seq
            assertEquals(0, rec.take().size) // waiting
            rpc(bob, ClientFrame.newBuilder().setMarkRead(MarkRead.newBuilder().setConversationId(dm).setSeq(first)))
            due()
            assertEquals(0, rec.take().size) // read on another device meanwhile: never sent

            rpc(alice, post(dm, "one"))
            rpc(alice, post(dm, "two"))
            due()
            val pushed = rec.take().map { it.second }
            assertEquals(listOf("one", "two"), pushed.map { it.body }.sorted())
            assertTrue(pushed.all { it.badge == 2 }) // refreshed when sent, not when decided

            rpc(bob, ClientFrame.newBuilder().setRemoveMember(me.startupme.orbits.proto.v1.RemoveMember.newBuilder().setConversationId(dm).setUserId(bob.user.id)))
            assertTrue(rpc(alice, create(t, Conversation.Kind.DM, listOf(bob.user.id))).conversations.getConversations(0).id != dm) // bob left: a new DM
        }
    }

    @Test
    fun `FCM does not wait or suppress an unread channel message while the recipient is online`() {
        val rec = Recorder()
        orbitsTest(settings.copy(pushDelaySeconds = 60), rec) {
            val t = team("alice", "bob")
            val (alice, bob) = t["alice"] to t["bob"]
            rest(HttpMethod.Put, "/v1/devices/current/push", bob.token, PushRegistration.newBuilder().setChannel(PushRegistration.Channel.FCM)
                .setAddress("fcm-token-bob").setAppId("me.startupme.orbits.stg").build()).parse(Ok.newBuilder())
            val channel = rpc(alice, create(t, Conversation.Kind.CHANNEL, listOf(bob.user.id), "dev")).conversations.getConversations(0).id
            rec.take()
            rest(HttpMethod.Put, "/v1/notification-settings", bob.token, UpdateNotificationSettings.newBuilder().putConversations(channel, NotificationLevel.ALL).build())
                .parse(NotificationSettings.newBuilder())
            connect(bob.token)
            assertTrue(currentServices!!.hub.isActive(bob.user.id))
            rpc(alice, post(channel, "unread channel message"))
            val push = rec.take().single().second
            assertEquals("unread channel message", push.body)
            assertEquals(t.workspace.name, push.workspaceName)
            assertEquals("#dev", push.conversationName)
            assertTrue(!push.directMessage)
        }
    }

    @Test
    fun `pushes are in the recipient's language`() {
        val rec = Recorder()
        orbitsTest(settings, rec) {
            val t = team("alice", "bob")
            val (alice, bob) = t["alice"] to t["bob"]
            rest(HttpMethod.Put, "/v1/me", bob.token, me.startupme.orbits.proto.v1.UpdateMe.newBuilder().setLocale("ko").build()).parse(me.startupme.orbits.proto.v1.Me.newBuilder())
            registerPush(bob)
            val channel = rpc(alice, create(t, Conversation.Kind.CHANNEL, emptyList(), "dev")).conversations.getConversations(0).id
            rpc(alice, ClientFrame.newBuilder().setAddMembers(me.startupme.orbits.proto.v1.AddMembers.newBuilder().setConversationId(channel).addUserIds(bob.user.id)))
            val push = rec.take().first { it.second.kind == Kind.ADDED_TO_CONVERSATION }.second
            assertEquals(Kind.ADDED_TO_CONVERSATION, push.kind)
            assertEquals("#dev에 추가됨", push.title)
            assertEquals("alice님이 나를 추가했습니다", push.body)
        }
    }

    @Test
    fun `DMs notify with a preview, and not while the recipient is active`() {
        val rec = Recorder()
        orbitsTest(settings, rec) {
            val t = team("alice", "bob")
            val (alice, bob) = t["alice"] to t["bob"]
            registerPush(bob)
            val dm = rpc(alice, create(t, Conversation.Kind.DM, listOf(bob.user.id))).conversations.getConversations(0).id
            // Set only the metadata reference; the push must never read the blob itself.
            val avatar = 1234L
            DriverManager.getConnection(System.getenv("ORBITS_TEST_DB_URL"), "orbits", "orbits").use { conn ->
                conn.prepareStatement("insert into workspace_profiles (workspace_id, user_id, avatar_upload_id, updated_at) values (?, ?, ?, 0)").use {
                    it.setLong(1, t.workspace.id); it.setLong(2, alice.user.id); it.setLong(3, avatar); it.executeUpdate()
                }
            }
            val seq = rpc(alice, post(dm, "hi bob")).sendResult.seq
            val (devices, push) = rec.take().single()
            assertEquals(Conversation.Kind.DM, push.conversationKind)
            assertEquals(seq, push.replyTargetSeq)
            assertEquals(avatar, push.senderAvatarUploadId)
            val (bytes, encrypted) = PushBody.of(PushRegistrationsRecord(), push)
            assertEquals(false, encrypted)
            val bare = com.google.protobuf.util.JsonFormat.parser().let { parser -> PushPayload.newBuilder().apply { parser.merge(bytes.decodeToString(), this) }.build() }
            assertEquals(0, bare.conversationKindValue)
            assertTrue(!bare.directMessage && bare.senderName.isEmpty() && bare.workspaceName.isEmpty() && bare.conversationName.isEmpty())
            assertEquals(0L, bare.replyTargetSeq)
            assertEquals(0L, bare.senderAvatarUploadId)
            assertEquals(0L, bare.senderId)
            assertEquals("", bare.title)
            assertEquals(setOf(bob.deviceId), devices)
            assertEquals(Kind.MESSAGE, push.kind)
            assertEquals("alice", push.title)
            assertEquals("hi bob", push.body)
            assertEquals(t.workspace.name, push.workspaceName)
            assertEquals("alice", push.conversationName)
            assertEquals("alice", push.senderName)
            assertTrue(push.directMessage)
            assertEquals(1, push.badge)
            assertEquals("c:$dm", push.collapseKey)

            val (b, _) = connect(bob.token) // bob is now looking
            rpc(alice, post(dm, "again"))
            assertEquals(0, rec.take().size)
            b.request(ClientFrame.newBuilder().setSetPresence(SetPresence.newBuilder().setStatus(PresenceStatus.AWAY)))
            rpc(alice, post(dm, "and again"))
            assertEquals(3, rec.take().single().second.badge)
        }
    }

    @Test
    fun `channels follow levels, mentions and @channel`() {
        val rec = Recorder()
        orbitsTest(settings, rec) {
            val t = team("alice", "bob", "carol")
            val (alice, bob, carol) = Triple(t["alice"], t["bob"], t["carol"])
            registerPush(bob); registerPush(carol)
            val ch = rpc(alice, create(t, Conversation.Kind.CHANNEL, listOf(bob.user.id, carol.user.id), "general")).conversations.getConversations(0).id
            rec.take()
            rpc(alice, post(ch, "hello all"))
            assertEquals(0, rec.take().size) // channels default to mentions only

            rpc(alice, post(ch, "@bob look", mentions = listOf(mention(bob.user.id))))
            val m = rec.take().single()
            assertEquals(setOf(bob.deviceId), m.first)
            assertEquals(Kind.MENTION, m.second.kind)
            assertEquals(Conversation.Kind.CHANNEL, m.second.conversationKind)
            assertEquals(0L, m.second.replyTargetSeq)
            assertEquals(0L, m.second.senderAvatarUploadId)
            assertTrue(m.second.highPriority)
            assertEquals("alice in #general", m.second.title)

            rpc(alice, post(ch, "@channel standup", mentions = listOf(Mention.newBuilder().setChannel(true).build())))
            assertEquals(setOf(bob.deviceId, carol.deviceId), rec.take().flatMap { it.first }.toSet())

            rest(HttpMethod.Put, "/v1/notification-settings", carol.token, UpdateNotificationSettings.newBuilder().putConversations(ch, NotificationLevel.ALL).build())
                .parse(NotificationSettings.newBuilder())
            rest(HttpMethod.Put, "/v1/notification-settings", bob.token, UpdateNotificationSettings.newBuilder().putConversations(ch, NotificationLevel.NOTHING).build())
                .parse(NotificationSettings.newBuilder())
            rpc(alice, post(ch, "@bob plain for carol", mentions = listOf(mention(bob.user.id))))
            val only = rec.take().single()
            assertEquals(setOf(carol.deviceId), only.first) // bob muted it; carol wants everything
            assertEquals(Kind.MESSAGE, only.second.kind)

            rest(HttpMethod.Put, "/v1/admin/server-policy", alice.token, ServerPolicy.newBuilder().setPublicServer(true).build())
            rest(HttpMethod.Put, "/v1/me/blocks/${alice.user.id}", bob.token)
            rest(HttpMethod.Put, "/v1/notification-settings", bob.token, UpdateNotificationSettings.newBuilder().putConversations(ch, NotificationLevel.ALL).build())
            rpc(alice, post(ch, "@channel blocked for Bob", mentions = listOf(Mention.newBuilder().setChannel(true).build())))
            assertEquals(setOf(carol.deviceId), rec.take().flatMap { it.first }.toSet())
        }
    }

    @Test
    fun `group DMs have previews but no direct message affordances`() {
        val rec = Recorder()
        orbitsTest(settings, rec) {
            val t = team("alice", "bob", "carol")
            val (alice, bob, carol) = Triple(t["alice"], t["bob"], t["carol"])
            registerPush(bob)
            val group = rpc(alice, create(t, Conversation.Kind.GROUP, listOf(bob.user.id, carol.user.id), "team")).conversations.getConversations(0).id
            rec.take()
            rpc(alice, post(group, "hi team"))
            val push = rec.take().single().second
            assertEquals(Kind.MESSAGE, push.kind)
            assertEquals("hi team", push.body)
            assertEquals(Conversation.Kind.GROUP, push.conversationKind)
            assertEquals(0L, push.replyTargetSeq)
            assertEquals(0L, push.senderAvatarUploadId)
        }
    }

    @Test
    fun `thread replies, reactions and mentions added by edits`() {
        val rec = Recorder()
        orbitsTest(settings, rec) {
            val t = team("alice", "bob", "carol")
            val (alice, bob, carol) = Triple(t["alice"], t["bob"], t["carol"])
            registerPush(bob); registerPush(carol)
            val ch = rpc(alice, create(t, Conversation.Kind.CHANNEL, listOf(bob.user.id, carol.user.id), "eng")).conversations.getConversations(0).id
            val root = rpc(bob, post(ch, "proposal")).sendResult.seq
            rec.take()
            rpc(alice, post(ch, "+1", thread = root))
            val reply = rec.take().single()
            assertEquals(setOf(bob.deviceId), reply.first) // carol is not in the thread
            assertEquals(Kind.THREAD_REPLY, reply.second.kind)
            assertEquals(root, reply.second.threadRootSeq)
            assertEquals(0L, reply.second.replyTargetSeq)

            val react = ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(ch).setClientMsgId(ids.incrementAndGet())
                .setPlain(Plain.newBuilder().setReaction(Reaction.newBuilder().setTargetSeq(root).setEmoji("👍"))))
            rpc(alice, react)
            assertEquals(0, rec.take().size) // reactions are off by default
            rest(HttpMethod.Put, "/v1/notification-settings", bob.token, UpdateNotificationSettings.newBuilder().setReactions(true).build()).parse(NotificationSettings.newBuilder())
            rpc(alice, react.apply { sendBuilder.clientMsgId = ids.incrementAndGet() })
            assertEquals("reacted 👍 to your message", rec.take().single().second.body)

            val mine = rpc(alice, post(ch, "draft")).sendResult.seq
            fun edit(mentions: List<Mention>) = ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(ch).setClientMsgId(ids.incrementAndGet())
                .setPlain(Plain.newBuilder().setEdit(MessageEdited.newBuilder().setTargetSeq(mine).setContent(Content.newBuilder().setText("c: draft").addAllMentions(mentions)))))
            rpc(alice, edit(listOf(mention(carol.user.id))))
            assertEquals(setOf(carol.deviceId) to Kind.MENTION, rec.take().single().let { it.first to it.second.kind })
            rpc(alice, edit(listOf(mention(carol.user.id))))
            assertEquals(0, rec.take().size) // she was already mentioned
        }
    }

    @Test
    fun `bots asking for a choice, E2EE content-free pushes, and hidden previews`() {
        val rec = Recorder()
        orbitsTest(settings, rec) {
            val t = team("alice", "bob")
            val (alice, bob) = t["alice"] to t["bob"]
            registerPush(bob)
            val bot = rest(HttpMethod.Post, "/v1/workspaces/${t.workspace.id}/bots", alice.token, CreateBot.newBuilder().setHandle("deployer").build())
                .parse(BotCreated.newBuilder()).build()
            val botAuth = AuthResult.newBuilder().setToken(bot.token).setUser(bot.bot.user).build()
            val dm = rpc(botAuth, create(t, Conversation.Kind.DM, listOf(bob.user.id))).conversations.getConversations(0).id
            rpc(botAuth, post(dm, "Deploy?", blocks = listOf(Block.newBuilder().setButton(Button.newBuilder().setActionId("ok").setLabel("Yes")).build())))
            val action = rec.take().single().second
            assertEquals(Kind.ACTION_REQUIRED, action.kind)
            assertEquals(0L, action.replyTargetSeq)
            assertEquals(0L, action.senderAvatarUploadId)

            val secret = rpc(alice, create(t, Conversation.Kind.DM, listOf(bob.user.id), e2ee = true)).conversations.getConversations(0).id
            rpc(alice, ClientFrame.newBuilder().setSubmitCommit(SubmitCommit.newBuilder().setConversationId(secret).setClientMsgId(ids.incrementAndGet())
                .setCommit(MlsCommit.newBuilder().setEpoch(0).setCommit(ByteString.copyFromUtf8("c")))))
            fun cipher(message: Boolean) = ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(secret).setClientMsgId(ids.incrementAndGet())
                .setCountsAsUnread(message).setCiphertext(Ciphertext.newBuilder().setEpoch(1).setMlsMessage(ByteString.copyFromUtf8("x"))))
            rec.take()
            rpc(alice, cipher(message = true))
            val e2ee = rec.take().single().second
            assertTrue(e2ee.e2Ee)
            assertTrue(e2ee.allowLocalEncryptedPreview)
            val (bareBytes, bareEncrypted) = PushBody.of(PushRegistrationsRecord(), e2ee)
            assertEquals(false, bareEncrypted)
            val bare = PushPayload.newBuilder().apply { jsonParser.merge(bareBytes.decodeToString(), this) }.build()
            assertTrue(!bare.allowLocalEncryptedPreview)
            assertEquals("", e2ee.title)
            assertEquals("", e2ee.body)
            assertEquals("", e2ee.workspaceName)
            assertEquals("", e2ee.conversationName)
            assertEquals("", e2ee.senderName)
            assertTrue(!e2ee.directMessage)
            assertEquals(Conversation.Kind.DM, e2ee.conversationKind)
            assertEquals(0L, e2ee.replyTargetSeq)
            assertEquals(0L, e2ee.senderAvatarUploadId)
            rpc(alice, cipher(message = false)) // e.g. an encrypted reaction
            assertEquals(0, rec.take().size)

            rest(HttpMethod.Put, "/v1/notification-settings", bob.token, UpdateNotificationSettings.newBuilder().setHidePreviews(true).build()).parse(NotificationSettings.newBuilder())
            rpc(alice, cipher(message = true))
            assertTrue(!rec.take().single().second.allowLocalEncryptedPreview)
            val plainDm = rpc(alice, create(t, Conversation.Kind.DM, listOf(bob.user.id))).conversations.getConversations(0).id
            rpc(alice, post(plainDm, "private"))
            val hidden = rec.take().single().second
            assertTrue(listOf(hidden.title, hidden.body, hidden.workspaceName, hidden.conversationName, hidden.senderName).all { it.isEmpty() })
            assertTrue(!hidden.directMessage)
            assertEquals(0L, hidden.replyTargetSeq)
            assertEquals(0L, hidden.senderAvatarUploadId)
        }
    }

    @Test
    fun `preview opt out revokes an encrypted grant already queued for delivery`() {
        val rec = Recorder()
        orbitsTest(settings.copy(pushDelaySeconds = 60), rec) {
            val t = team("alice", "bob")
            val (alice, bob) = t["alice"] to t["bob"]
            registerPush(bob)
            val secret = rpc(alice, create(t, Conversation.Kind.DM, listOf(bob.user.id), e2ee = true)).conversations.getConversations(0).id
            rpc(alice, ClientFrame.newBuilder().setSubmitCommit(SubmitCommit.newBuilder().setConversationId(secret).setClientMsgId(ids.incrementAndGet())
                .setCommit(MlsCommit.newBuilder().setEpoch(0).setCommit(ByteString.copyFromUtf8("test commit")))))
            rpc(alice, ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(secret).setClientMsgId(ids.incrementAndGet())
                .setCountsAsUnread(true).setCiphertext(Ciphertext.newBuilder().setEpoch(1).setMlsMessage(ByteString.copyFromUtf8("test ciphertext")))))
            assertEquals(0, rec.take().size) // TRIGGER is done, the PUSH is queued but not due yet.
            rest(HttpMethod.Put, "/v1/notification-settings", bob.token, UpdateNotificationSettings.newBuilder().setHidePreviews(true).build()).parse(NotificationSettings.newBuilder())
            currentServices!!.db.tx { it.update(me.startupme.orbits.db.Tables.OUTBOX).set(me.startupme.orbits.db.Tables.OUTBOX.DUE_AT, 0L).execute() }
            assertTrue(!rec.take().single().second.allowLocalEncryptedPreview)
        }
    }

    @Test
    fun `server disabled previews never authorize a locally decrypted preview`() {
        val rec = Recorder()
        orbitsTest(settings.copy(pushPreviews = false), rec) {
            val t = team("alice", "bob")
            val (alice, bob) = t["alice"] to t["bob"]
            registerPush(bob)
            val secret = rpc(alice, create(t, Conversation.Kind.DM, listOf(bob.user.id), e2ee = true)).conversations.getConversations(0).id
            rpc(alice, ClientFrame.newBuilder().setSubmitCommit(SubmitCommit.newBuilder().setConversationId(secret).setClientMsgId(ids.incrementAndGet())
                .setCommit(MlsCommit.newBuilder().setEpoch(0).setCommit(ByteString.copyFromUtf8("test commit")))))
            rec.take()
            rpc(alice, ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(secret).setClientMsgId(ids.incrementAndGet())
                .setCountsAsUnread(true).setCiphertext(Ciphertext.newBuilder().setEpoch(1).setMlsMessage(ByteString.copyFromUtf8("test ciphertext")))))
            val notification = rec.take().single().second
            assertTrue(notification.e2Ee)
            assertTrue(!notification.allowLocalEncryptedPreview)
        }
    }

    @Test
    fun `pause and do-not-disturb hold pushes back`() {
        val rec = Recorder()
        orbitsTest(settings, rec) {
            val t = team("alice", "bob")
            val (alice, bob) = t["alice"] to t["bob"]
            registerPush(bob)
            val dm = rpc(alice, create(t, Conversation.Kind.DM, listOf(bob.user.id))).conversations.getConversations(0).id
            suspend fun update(f: UpdateNotificationSettings.Builder.() -> Unit) =
                rest(HttpMethod.Put, "/v1/notification-settings", bob.token, UpdateNotificationSettings.newBuilder().apply(f).build()).parse(NotificationSettings.newBuilder())

            update { pausedUntil = now() + 60_000 }
            rpc(alice, post(dm, "paused"))
            assertEquals(0, rec.take().size)
            update { pausedUntil = 0 }

            val utc = ZonedDateTime.now(ZoneOffset.UTC)
            val minute = utc.hour * 60 + utc.minute
            update { dnd = DoNotDisturb.newBuilder().setEnabled(true).setStartMinute((minute + 1439) % 1440).setEndMinute((minute + 2) % 1440).setTimeZone("UTC").build() }
            rpc(alice, post(dm, "night"))
            assertEquals(0, rec.take().size)
            update { dnd = DoNotDisturb.getDefaultInstance() }
            rpc(alice, post(dm, "morning"))
            assertEquals(1, rec.take().size)
        }
    }

    @Test
    fun `retracts, read on another device, new devices, added and scope changes`() {
        val rec = Recorder()
        orbitsTest(settings, rec) {
            val t = team("alice", "bob")
            val (alice, bob) = t["alice"] to t["bob"]
            registerPush(bob)
            val second = rest(HttpMethod.Post, "/v1/auth/login", body = LoginRequest.newBuilder().setHandle("bob").setPassword(PASSWORD).setDeviceName("bob tablet").build())
                .parse(AuthResult.newBuilder()).build()
            val signIn = rec.take().single()
            assertEquals(setOf(bob.deviceId), signIn.first) // the new device itself is not told
            assertEquals(Kind.NEW_DEVICE, signIn.second.kind)
            assertTrue(signIn.second.body.contains("bob tablet"))
            registerPush(second)

            val group = rpc(alice, create(t, Conversation.Kind.GROUP, listOf(bob.user.id))).conversations.getConversations(0).id
            val seq = rpc(alice, post(group, "oops")).sendResult.seq
            rec.take()
            rpc(alice, ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(group).setClientMsgId(ids.incrementAndGet())
                .setPlain(Plain.newBuilder().setDelete(MessageDeleted.newBuilder().setTargetSeq(seq)))))
            val retract = rec.take().single { it.first.contains(bob.deviceId) }.second
            assertEquals(Kind.RETRACT, retract.kind)
            assertTrue(retract.silent)

            rpc(alice, post(group, "unread one"))
            rec.take()
            rpc(bob, ClientFrame.newBuilder().setMarkRead(MarkRead.newBuilder().setConversationId(group).setSeq(99)))
            val read = rec.take().single()
            assertEquals(setOf(second.deviceId), read.first) // only bob's other device
            assertEquals(Kind.READ, read.second.kind)
            assertEquals(0, read.second.badge)

            val channel = rpc(alice, create(t, Conversation.Kind.CHANNEL, emptyList(), "ops")).conversations.getConversations(0).id
            rpc(alice, ClientFrame.newBuilder().setAddMembers(me.startupme.orbits.proto.v1.AddMembers.newBuilder().setConversationId(channel).addUserIds(bob.user.id)))
            val added = rec.take().first { it.second.kind == Kind.ADDED_TO_CONVERSATION }.second
            assertEquals("Added to #ops", added.title)

            rest(HttpMethod.Put, "/v1/workspaces/${t.workspace.id}/members/${bob.user.id}/scopes", alice.token, SetScopes.getDefaultInstance()).parse(Ok.newBuilder())
            val scopes = rec.take().single().second
            assertEquals(Kind.SCOPES_CHANGED, scopes.kind)
            assertTrue(scopes.silent)
        }
    }

    @Test
    fun `badge modes and mention counts`() {
        val rec = Recorder()
        orbitsTest(settings, rec) {
            val t = team("alice", "bob")
            val (alice, bob) = t["alice"] to t["bob"]
            registerPush(bob)
            val dm = rpc(alice, create(t, Conversation.Kind.DM, listOf(bob.user.id))).conversations.getConversations(0).id
            val ch = rpc(alice, create(t, Conversation.Kind.CHANNEL, listOf(bob.user.id), "general")).conversations.getConversations(0).id
            rpc(alice, post(ch, "noise"))
            rpc(alice, post(ch, "@bob", mentions = listOf(mention(bob.user.id))))
            rpc(alice, post(dm, "dm"))
            assertEquals(2, rec.take().last().second.badge) // DMs and mentions: 1 DM + 1 mention

            val listed = rpc(bob, ClientFrame.newBuilder().setListConversations(ListConversations.getDefaultInstance())).conversations.conversationsList
            assertEquals(1, listed.single { it.id == ch }.mentionCount)
            assertEquals(2, listed.single { it.id == ch }.unreadCount)

            rest(HttpMethod.Put, "/v1/notification-settings", bob.token, UpdateNotificationSettings.newBuilder().setBadge(BadgeMode.ALL_UNREAD).build()).parse(NotificationSettings.newBuilder())
            rpc(alice, post(dm, "dm 2"))
            assertEquals(4, rec.take().single().second.badge) // everything unread: 2 in the channel + 2 DMs
        }
    }

    @Test
    fun `workspace presets - all, mentions and DMs, DMs only, mute`() {
        val rec = Recorder()
        orbitsTest(settings, rec) {
            val t = team("alice", "bob")
            val (alice, bob) = t["alice"] to t["bob"]
            registerPush(bob)
            val dm = rpc(alice, create(t, Conversation.Kind.DM, listOf(bob.user.id))).conversations.getConversations(0).id
            val group = rpc(alice, create(t, Conversation.Kind.GROUP, listOf(bob.user.id), "secret")).conversations.getConversations(0).id
            val ch = rpc(alice, create(t, Conversation.Kind.CHANNEL, listOf(bob.user.id), "general")).conversations.getConversations(0).id
            rec.take()
            suspend fun preset(level: NotificationLevel) = rest(HttpMethod.Put, "/v1/notification-settings", bob.token,
                UpdateNotificationSettings.newBuilder().putWorkspaceDefaults(t.workspace.id, level).build()).parse(NotificationSettings.newBuilder())
            /** Which of channel message, channel mention, DM and group message reach bob. */
            suspend fun reached(): List<Boolean> = listOf(
                post(ch, "hi all"), post(ch, "@bob", mentions = listOf(mention(bob.user.id))), post(dm, "dm"), post(group, "group"),
            ).map { rpc(alice, it); rec.take().isNotEmpty() }

            preset(NotificationLevel.ALL)
            assertEquals(listOf(true, true, true, true), reached())
            preset(NotificationLevel.MENTIONS)
            assertEquals(listOf(false, true, true, true), reached())
            preset(NotificationLevel.DMS_ONLY)
            assertEquals(listOf(false, false, true, true), reached())
            preset(NotificationLevel.NOTHING)
            assertEquals(listOf(false, false, false, false), reached())

            // A conversation override still wins, but DMs only is not one.
            rest(HttpMethod.Put, "/v1/notification-settings", bob.token, UpdateNotificationSettings.newBuilder().putConversations(dm, NotificationLevel.ALL).build())
                .parse(NotificationSettings.newBuilder())
            assertEquals(listOf(false, false, true, false), reached())
            assertEquals(400, rest(HttpMethod.Put, "/v1/notification-settings", bob.token,
                UpdateNotificationSettings.newBuilder().putConversations(ch, NotificationLevel.DMS_ONLY).build()).status.value)
        }
    }

    @Test
    fun `reading a thread clears its mentions from the badge without reading the channel`() {
        val rec = Recorder()
        orbitsTest(Settings(webhookAllowPrivate = true, pushDelaySeconds = 60), rec) {
            val s = currentServices!!
            suspend fun due() { s.outbox.drain(); s.db.tx { it.update(me.startupme.orbits.db.Tables.OUTBOX).set(me.startupme.orbits.db.Tables.OUTBOX.DUE_AT, 0L).execute() } }
            val t = team("alice", "bob")
            val (alice, bob) = t["alice"] to t["bob"]
            registerPush(bob)
            val tablet = rest(HttpMethod.Post, "/v1/auth/login", body = LoginRequest.newBuilder().setHandle("bob").setPassword(PASSWORD).setDeviceName("tablet").build())
                .parse(AuthResult.newBuilder()).build()
            registerPush(tablet)
            val ch = rpc(alice, create(t, Conversation.Kind.CHANNEL, listOf(bob.user.id), "eng")).conversations.getConversations(0).id
            val root = rpc(alice, post(ch, "proposal")).sendResult.seq
            val other = rpc(alice, post(ch, "other thread")).sendResult.seq
            val reply = rpc(alice, post(ch, "@bob look", thread = root, mentions = listOf(mention(bob.user.id)))).sendResult.seq
            rpc(alice, post(ch, "@bob here too", thread = other, mentions = listOf(mention(bob.user.id))))
            rpc(alice, post(ch, "@bob top", mentions = listOf(mention(bob.user.id))))
            due(); rec.take()
            suspend fun badge() = rest(HttpMethod.Get, "/v1/notifications/badge", bob.token).parse(me.startupme.orbits.proto.v1.BadgeCount.newBuilder()).count
            suspend fun mentions() = rpc(bob, ClientFrame.newBuilder().setListConversations(ListConversations.getDefaultInstance()))
                .conversations.conversationsList.single { it.id == ch }
            assertEquals(3, badge())

            val (phone, _) = connect(bob.token)
            phone.request(ClientFrame.newBuilder().setMarkRead(MarkRead.newBuilder().setConversationId(ch).setSeq(reply).setThreadRootSeq(root)))
            val state = phone.push(ServerFrame.BodyCase.THREAD_READ_STATE).threadReadState
            assertEquals(listOf(root, reply, 2, 2), listOf(state.rootSeq, state.lastReadSeq, state.mentionCount.toLong(), state.badge.toLong()))
            assertEquals(2, badge())
            val listed = mentions()
            assertEquals(2, listed.mentionCount) // the other thread and the top-level mention remain
            assertEquals(0L, listed.lastReadSeq) // the channel itself is still unread
            val read = rec.take().single().second // only the tablet: the phone is the reading device
            assertEquals(Kind.READ, read.kind)
            assertEquals(root, read.threadRootSeq)
            assertEquals(2, read.badge)

            // Already read: no push, no state. Not a root or not a member: refused.
            assertTrue(phone.request(ClientFrame.newBuilder().setMarkRead(MarkRead.newBuilder().setConversationId(ch).setSeq(reply).setThreadRootSeq(root))).hasOk())
            assertEquals(0, rec.take().size)
            assertEquals(me.startupme.orbits.proto.v1.Error.Code.NOT_FOUND, phone.request(ClientFrame.newBuilder().setMarkRead(MarkRead.newBuilder().setConversationId(ch).setSeq(reply).setThreadRootSeq(reply))).error.code)

            // A reply to a thread read past it before its delayed push went out is not pushed.
            phone.close()
            rpc(bob, post(ch, "my take", thread = root))
            due(); rec.take()
            val late = rpc(alice, post(ch, "answer", thread = root)).sendResult.seq
            rpc(bob, ClientFrame.newBuilder().setMarkRead(MarkRead.newBuilder().setConversationId(ch).setSeq(late).setThreadRootSeq(root)))
            due()
            assertTrue(rec.take().none { it.second.kind == Kind.THREAD_REPLY })
            rpc(alice, post(ch, "still there?", thread = root))
            due()
            assertTrue(rec.take().any { it.second.kind == Kind.THREAD_REPLY }) // unread replies still go out

            // Reading the channel as before still clears everything.
            rpc(bob, ClientFrame.newBuilder().setMarkRead(MarkRead.newBuilder().setConversationId(ch).setSeq(999)))
            assertEquals(0, badge())
        }
    }
}
