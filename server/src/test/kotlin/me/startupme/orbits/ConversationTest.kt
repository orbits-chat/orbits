package me.startupme.orbits

import io.ktor.http.HttpMethod
import io.ktor.websocket.CloseReason
import me.startupme.orbits.proto.v1.AddMembers
import me.startupme.orbits.proto.v1.ChangePassword
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.CreateUpload
import me.startupme.orbits.proto.v1.CreateWorkspace
import me.startupme.orbits.proto.v1.DeleteConversation
import me.startupme.orbits.proto.v1.Error
import me.startupme.orbits.proto.v1.FileUrl
import me.startupme.orbits.proto.v1.GetHistory
import me.startupme.orbits.proto.v1.GetThread
import me.startupme.orbits.proto.v1.JoinChannel
import me.startupme.orbits.proto.v1.ListChannels
import me.startupme.orbits.proto.v1.Me
import me.startupme.orbits.proto.v1.Member
import me.startupme.orbits.proto.v1.Members
import me.startupme.orbits.proto.v1.Membership
import me.startupme.orbits.proto.v1.Mention
import me.startupme.orbits.proto.v1.MessagePosted
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.Reaction
import me.startupme.orbits.proto.v1.RemoveMember
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.SetScopes
import me.startupme.orbits.proto.v1.UpdateConversation
import me.startupme.orbits.proto.v1.UpdateMe
import me.startupme.orbits.proto.v1.UpdateProfile
import me.startupme.orbits.proto.v1.UploadTicket
import me.startupme.orbits.proto.v1.User
import me.startupme.orbits.proto.v1.Workspace
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** P0: conversation management, public channels, threads, jump-to-message, profiles and mentions, rate limits. */
class ConversationTest {
    private val ids = AtomicLong(20_000)

    private fun create(t: Team, kind: Conversation.Kind, name: String = "", members: List<Long> = emptyList(), e2ee: Boolean = false) =
        ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id)
            .setKind(kind).setName(name).addAllMemberIds(members).setE2Ee(e2ee))

    private fun post(conv: Long, text: String, thread: Long = 0, mentions: List<Mention> = emptyList()) = ClientFrame.newBuilder().setSend(
        Send.newBuilder().setConversationId(conv).setClientMsgId(ids.incrementAndGet()).setPlain(Plain.newBuilder().setMessage(
            MessagePosted.newBuilder().setThreadRootSeq(thread).setContent(Content.newBuilder().setText(text).addAllMentions(mentions)))))

    private fun history(conv: Long) = ClientFrame.newBuilder().setGetHistory(GetHistory.newBuilder().setConversationId(conv).setLimit(200))

    @Test
    fun `add, leave and remove members with membership events`() = orbitsTest {
        val t = team("alice", "bob", "carol", "dave")
        val (a, _) = connect(t["alice"].token)
        val (c, _) = connect(t["carol"].token)
        val group = a.request(create(t, Conversation.Kind.GROUP, members = listOf(t["bob"].user.id))).conversations.getConversations(0).id
        val dm = a.request(create(t, Conversation.Kind.DM, members = listOf(t["bob"].user.id))).conversations.getConversations(0).id

        assertEquals(Error.Code.INVALID, a.request(ClientFrame.newBuilder().setAddMembers(AddMembers.newBuilder().setConversationId(dm).addUserIds(t["carol"].user.id))).error.code)
        assertEquals(Error.Code.NOT_FOUND, a.request(ClientFrame.newBuilder().setAddMembers(AddMembers.newBuilder().setConversationId(group).addUserIds(999_999))).error.code)
        val added = a.request(ClientFrame.newBuilder().setAddMembers(AddMembers.newBuilder().setConversationId(group).addUserIds(t["carol"].user.id))).conversations.getConversations(0)
        assertEquals(3, added.memberCount)
        assertEquals(group, c.push(ServerFrame.BodyCase.CONVERSATION_UPDATED).conversationUpdated.conversation.id)
        val joined = c.request(history(group)).events.eventsList.single().membership
        assertEquals(Membership.Change.JOINED, joined.change)
        assertEquals(t["carol"].user.id, joined.userId)
        assertEquals(t["alice"].user.id, joined.actorId)

        // carol leaves: she is told, loses access, and alice sees LEFT
        assertTrue(c.request(ClientFrame.newBuilder().setRemoveMember(RemoveMember.newBuilder().setConversationId(group).setUserId(t["carol"].user.id))).hasOk())
        assertEquals(group, c.push(ServerFrame.BodyCase.CONVERSATION_REMOVED).conversationRemoved.conversationId)
        assertEquals(Error.Code.NOT_FOUND, c.request(history(group)).error.code)
        assertEquals(Membership.Change.LEFT, a.request(history(group)).events.eventsList.last().membership.change)

        // removing someone else from a channel needs channels:manage
        val channel = a.request(create(t, Conversation.Kind.CHANNEL, "general", listOf(t["bob"].user.id, t["carol"].user.id))).conversations.getConversations(0).id
        rest(HttpMethod.Put, "/v1/workspaces/${t.workspace.id}/members/${t["carol"].user.id}/scopes", t["alice"].token, SetScopes.getDefaultInstance()).parse(Ok.newBuilder())
        assertEquals(Error.Code.FORBIDDEN, c.request(ClientFrame.newBuilder().setRemoveMember(RemoveMember.newBuilder().setConversationId(channel).setUserId(t["bob"].user.id))).error.code)
        assertTrue(a.request(ClientFrame.newBuilder().setRemoveMember(RemoveMember.newBuilder().setConversationId(channel).setUserId(t["bob"].user.id))).hasOk())
        val removed = a.request(history(channel)).events.eventsList.last().membership
        assertEquals(Membership.Change.REMOVED, removed.change)
        assertEquals(t["alice"].user.id, removed.actorId)
    }

    @Test
    fun `rename, topic, archive and delete`() = orbitsTest {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        rest(HttpMethod.Put, "/v1/workspaces/${t.workspace.id}/members/${t["bob"].user.id}/scopes", t["alice"].token, SetScopes.getDefaultInstance()).parse(Ok.newBuilder())
        val channel = a.request(create(t, Conversation.Kind.CHANNEL, "general", listOf(t["bob"].user.id))).conversations.getConversations(0).id
        fun update(f: UpdateConversation.Builder.() -> Unit) = ClientFrame.newBuilder().setUpdateConversation(UpdateConversation.newBuilder().setConversationId(channel).apply(f))

        assertEquals("standup at 10", b.request(update { topic = "standup at 10" }).conversations.getConversations(0).topic)
        assertEquals(Error.Code.FORBIDDEN, b.request(update { name = "random" }).error.code)
        val renamed = a.request(update { name = "announcements" }).conversations.getConversations(0)
        assertEquals("announcements", renamed.name)
        assertEquals("standup at 10", renamed.topic) // unset fields do not change
        var pushed = b.push(ServerFrame.BodyCase.CONVERSATION_UPDATED).conversationUpdated.conversation
        while (pushed.name != "announcements") pushed = b.push(ServerFrame.BodyCase.CONVERSATION_UPDATED).conversationUpdated.conversation

        assertTrue(a.request(update { archived = true }).conversations.getConversations(0).archived)
        assertEquals(Error.Code.INVALID, b.request(post(channel, "hello?")).error.code)
        a.request(update { archived = false })
        assertTrue(b.request(post(channel, "hello!")).hasSendResult())

        val dm = a.request(create(t, Conversation.Kind.DM, members = listOf(t["bob"].user.id))).conversations.getConversations(0).id
        assertEquals(Error.Code.INVALID, a.request(ClientFrame.newBuilder().setUpdateConversation(UpdateConversation.newBuilder().setConversationId(dm).setName("x"))).error.code)

        assertEquals(Error.Code.FORBIDDEN, b.request(ClientFrame.newBuilder().setDeleteConversation(DeleteConversation.newBuilder().setConversationId(channel))).error.code)
        assertTrue(a.request(ClientFrame.newBuilder().setDeleteConversation(DeleteConversation.newBuilder().setConversationId(channel))).hasOk())
        assertEquals(channel, b.push(ServerFrame.BodyCase.CONVERSATION_REMOVED).conversationRemoved.conversationId)
        assertEquals(Error.Code.NOT_FOUND, a.request(history(channel)).error.code)
    }

    @Test
    fun `browse and join public channels`() = orbitsTest {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val general = a.request(create(t, Conversation.Kind.CHANNEL, "General")).conversations.getConversations(0).id
        a.request(create(t, Conversation.Kind.CHANNEL, "random"))
        a.request(create(t, Conversation.Kind.CHANNEL, "secret-e2ee", e2ee = true))
        val group = a.request(create(t, Conversation.Kind.GROUP, members = listOf(t["alice"].user.id, t["bob"].user.id))).conversations.getConversations(0).id
        val bobsOwn = b.request(ClientFrame.newBuilder().setRemoveMember(RemoveMember.newBuilder().setConversationId(group).setUserId(t["bob"].user.id)))
        assertTrue(bobsOwn.hasOk())

        val all = b.request(ClientFrame.newBuilder().setListChannels(ListChannels.newBuilder().setWorkspaceId(t.workspace.id))).conversations.conversationsList
        assertEquals(listOf("General", "random", "secret-e2ee"), all.map { it.name })
        assertEquals(1, all.first().memberCount)
        assertEquals(0, all.first().memberIdsCount) // browsing does not reveal who is inside
        val found = b.request(ClientFrame.newBuilder().setListChannels(ListChannels.newBuilder().setWorkspaceId(t.workspace.id).setQuery("gen"))).conversations.conversationsList
        assertEquals(listOf(general), found.map { it.id })

        val joined = b.request(ClientFrame.newBuilder().setJoinChannel(JoinChannel.newBuilder().setConversationId(general))).conversations.getConversations(0)
        assertEquals(2, joined.memberCount)
        assertEquals(Membership.Change.JOINED, b.request(history(general)).events.eventsList.last().membership.change)
        assertEquals(Error.Code.INVALID, b.request(ClientFrame.newBuilder().setJoinChannel(JoinChannel.newBuilder().setConversationId(group))).error.code)
        assertEquals(Error.Code.INVALID, b.request(ClientFrame.newBuilder().setJoinChannel(JoinChannel.newBuilder().setConversationId(all.last().id))).error.code)
    }

    @Test
    fun `read a thread and jump to a message`() = orbitsTest {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val conv = a.request(create(t, Conversation.Kind.GROUP, members = listOf(t["bob"].user.id))).conversations.getConversations(0).id
        val root = a.request(post(conv, "root")).sendResult.seq
        a.request(post(conv, "unrelated"))
        val reply = a.request(post(conv, "reply", thread = root)).sendResult.seq
        a.request(ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(conv).setClientMsgId(ids.incrementAndGet())
            .setPlain(Plain.newBuilder().setReaction(Reaction.newBuilder().setTargetSeq(reply).setEmoji("👍")))))
        repeat(20) { a.request(post(conv, "filler $it")) }

        val thread = a.request(ClientFrame.newBuilder().setGetThread(GetThread.newBuilder().setConversationId(conv).setRootSeq(root))).events.eventsList
        assertEquals(listOf("root", "reply"), thread.filter { it.plain.hasMessage() }.map { it.plain.message.content.text })
        assertEquals("👍", thread.last().plain.reaction.emoji)

        val window = a.request(ClientFrame.newBuilder().setGetHistory(GetHistory.newBuilder().setConversationId(conv).setAroundSeq(10).setLimit(6))).events
        assertEquals((7L..12L).toList(), window.eventsList.map { it.seq })
        assertTrue(window.hasMore)
        assertTrue(window.hasNewer)
    }

    @Test
    fun `workspace profiles are searchable and mentionable by name`() = orbitsTest(Settings(openWorkspaceCreation = true)) {
        val t = team("alice", "minji", "bob")
        val (a, _) = connect(t["alice"].token)
        val (b, _) = connect(t["bob"].token)
        val profile = rest(HttpMethod.Put, "/v1/workspaces/${t.workspace.id}/profile", t["minji"].token,
            UpdateProfile.newBuilder().setDisplayName("Minji Kim").setTitle("Designer").build()).parse(Member.newBuilder())
        assertEquals("Minji Kim", profile.profile.displayName)
        val heard = b.push(ServerFrame.BodyCase.PROFILE_UPDATED).profileUpdated
        assertEquals(t["minji"].user.id, heard.userId)
        assertEquals("Designer", heard.profile.title)

        // the profile is per workspace: another workspace does not see it
        val other = rest(HttpMethod.Post, "/v1/workspaces", t["minji"].token, CreateWorkspace.newBuilder().setName("side").build()).parse(Workspace.newBuilder())
        assertEquals("", rest(HttpMethod.Get, "/v1/workspaces/${other.id}/members/${t["minji"].user.id}", t["minji"].token).parse(Member.newBuilder()).profile.displayName)

        suspend fun search(q: String) = rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/members?query=${java.net.URLEncoder.encode(q, "UTF-8")}", t["alice"].token)
        assertEquals(listOf("minji"), search("kim").parse(Members.newBuilder()).membersList.map { it.user.handle })   // word of the profile name
        assertEquals(listOf("minji"), search("@min").parse(Members.newBuilder()).membersList.map { it.user.handle })  // handle prefix
        assertEquals(listOf("bob"), search("bo").parse(Members.newBuilder()).membersList.map { it.user.handle })
        assertEquals(0, search("im").parse(Members.newBuilder()).membersCount) // not a substring search

        val conv = a.request(create(t, Conversation.Kind.GROUP, members = listOf(t["bob"].user.id))).conversations.getConversations(0).id
        val text = "hi @Minji Kim"
        val mention = Mention.newBuilder().setUserId(t["minji"].user.id).setOffset(3).setLength(10).build()
        assertTrue(a.request(post(conv, text, mentions = listOf(mention))).hasSendResult())
        val outsider = signup("zed", invite(t["minji"].token, other.id))
        assertEquals(Error.Code.INVALID, a.request(post(conv, "hi @zed", mentions = listOf(Mention.newBuilder().setUserId(outsider.user.id).setOffset(3).setLength(4).build()))).error.code)
    }

    @Test
    fun `avatars are visible to workspace mates only and never attachable`() = orbitsTest(Settings(openWorkspaceCreation = true)) {
        val t = team("alice", "bob")
        val bytes = "png".toByteArray()
        val ticket = rest(HttpMethod.Post, "/v1/uploads", t["bob"].token, CreateUpload.newBuilder().setName("me.png").setMime("image/png").setSize(bytes.size.toLong()).build())
            .parse(UploadTicket.newBuilder()).build()
        val put = HttpRequest.newBuilder(URI(ticket.url)).PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
        ticket.headersMap.forEach { (k, v) -> put.header(k, v) }
        HttpClient.newHttpClient().send(put.build(), HttpResponse.BodyHandlers.discarding())

        rest(HttpMethod.Put, "/v1/workspaces/${t.workspace.id}/profile", t["bob"].token, UpdateProfile.newBuilder().setAvatarUploadId(ticket.uploadId).build()).parse(Member.newBuilder())
        rest(HttpMethod.Get, "/v1/uploads/${ticket.uploadId}", t["alice"].token).parse(FileUrl.newBuilder())
        val lonely = signup("lonely", invite(t["alice"].token, rest(HttpMethod.Post, "/v1/workspaces", t["alice"].token,
            CreateWorkspace.newBuilder().setName("x").build()).parse(Workspace.newBuilder()).id))
        assertEquals(404, rest(HttpMethod.Get, "/v1/uploads/${ticket.uploadId}", lonely.token).status.value)

        val (b, _) = connect(t["bob"].token)
        val conv = b.request(create(t, Conversation.Kind.DM, members = listOf(t["alice"].user.id))).conversations.getConversations(0).id
        val attach = ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(conv).setClientMsgId(ids.incrementAndGet()).setPlain(Plain.newBuilder()
            .setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().addAttachments(me.startupme.orbits.proto.v1.Attachment.newBuilder().setUploadId(ticket.uploadId))))))
        assertEquals(Error.Code.INVALID, b.request(attach).error.code)
    }

    @Test
    fun `display name, password change and user lookup`() = orbitsTest(Settings(openSignup = true)) {
        val t = team("alice", "bob")
        val stranger = signup("stranger") // open signup, no shared workspace
        assertEquals("Alice A.", rest(HttpMethod.Put, "/v1/me", t["alice"].token, UpdateMe.newBuilder().setDisplayName("Alice A.").build())
            .parse(Me.newBuilder()).user.displayName)
        assertEquals("Alice A.", rest(HttpMethod.Get, "/v1/users/by-handle/alice", t["bob"].token).parse(User.newBuilder()).displayName)
        assertEquals(t["bob"].user.id, rest(HttpMethod.Get, "/v1/users/${t["bob"].user.id}", t["alice"].token).parse(User.newBuilder()).id)
        assertEquals(404, rest(HttpMethod.Get, "/v1/users/${t["alice"].user.id}", stranger.token).status.value)

        val (other, _) = connect(rest(HttpMethod.Post, "/v1/auth/login", body = me.startupme.orbits.proto.v1.LoginRequest.newBuilder()
            .setHandle("alice").setPassword(PASSWORD).build()).parse(me.startupme.orbits.proto.v1.AuthResult.newBuilder()).token)
        assertEquals(403, rest(HttpMethod.Put, "/v1/me/password", t["alice"].token,
            ChangePassword.newBuilder().setCurrentPassword("wrong-one").setNewPassword("brand-new-pass").build()).status.value)
        rest(HttpMethod.Put, "/v1/me/password", t["alice"].token,
            ChangePassword.newBuilder().setCurrentPassword(PASSWORD).setNewPassword("brand-new-pass").build()).parse(Ok.newBuilder())
        assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, other.closeReason()?.code) // other devices are signed out
        assertEquals(200, rest(HttpMethod.Get, "/v1/me", t["alice"].token).status.value)  // this one stays
    }

    @Test
    fun `api calls are rate limited per account`() = orbitsTest {
        val t = team("alice", "bob")
        val (a, _) = connect(t["alice"].token)
        val conv = a.request(create(t, Conversation.Kind.DM, members = listOf(t["bob"].user.id))).conversations.getConversations(0).id
        val codes = (1..40).map { a.request(post(conv, "spam $it")).error.code }
        assertTrue(codes.count { it == Error.Code.RATE_LIMITED } >= 5, "$codes")
        assertFalse(codes.take(25).contains(Error.Code.RATE_LIMITED))
    }
}
