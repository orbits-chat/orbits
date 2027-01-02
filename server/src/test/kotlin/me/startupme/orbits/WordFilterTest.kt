package me.startupme.orbits

import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod.Companion.Get
import io.ktor.http.HttpMethod.Companion.Post
import io.ktor.http.HttpMethod.Companion.Put
import kotlin.test.*
import me.startupme.orbits.proto.v1.*

class WordFilterTest {
    @Test fun `Latin entries match whole words, others match anywhere, and disguises do not help`() {
        assertNull(WordFilter.compile("\n  \n"))
        val pattern = WordFilter.compile("Darn\n나쁜말\nbad phrase\nc++")!!
        fun hit(text: String) = pattern.containsMatchIn(WordFilter.normalize(text))
        for (text in listOf("darn", "oh DARN!", "ｄａｒｎ it", "da\u200brn", "darn이네", "이나쁜말은", "a bad  phrase", "use c++ now")) assertTrue(hit(text), text)
        for (text in listOf("darning socks", "나쁜 말", "badphrase", "", "c+")) assertFalse(hit(text), text)
    }

    @Test fun `only the server admin sets the list and it refuses new text, not encrypted or existing text`() = orbitsTest {
        val t = team("alice", "bob")
        val alice = t["alice"].token
        val bob = t["bob"].token
        val ws = t.workspace.id
        val (a, _) = connect(alice)
        var nonce = 0L
        suspend fun create(name: String, encrypted: Boolean = false) = a.request(ClientFrame.newBuilder().setCreateConversation(
            CreateConversation.newBuilder().setWorkspaceId(ws).setKind(Conversation.Kind.CHANNEL).setName(name).setE2Ee(encrypted)))
        suspend fun plain(id: Long, body: Plain.Builder) = a.request(ClientFrame.newBuilder().setSend(
            Send.newBuilder().setConversationId(id).setClientMsgId(++nonce).setPlain(body)))
        fun message(text: String) = Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText(text)))
        fun edit(seq: Long, text: String) = Plain.newBuilder().setEdit(MessageEdited.newBuilder().setTargetSeq(seq).setContent(Content.newBuilder().setText(text)))
        val policy = "/v1/admin/server-policy"
        suspend fun block(words: String, token: String = alice) = rest(Put, policy, token, ServerPolicy.newBuilder().setPublicServer(false).setBlockedWords(words).build())

        val id = create("general").conversations.conversationsList.single().id
        val old = plain(id, message("darn, before the list")).sendResult.seq
        assertEquals(403, block("darn", bob).status.value)
        assertEquals(400, block("a").status.value)
        assertEquals("darn\n나쁜말", block(" darn \n\n나쁜말\ndarn").parse(ServerPolicy.newBuilder()).blockedWords)
        // Leaving the field out keeps the list, and the public policy does not reveal it.
        assertEquals("darn\n나쁜말", rest(Put, policy, alice, ServerPolicy.newBuilder().setPublicServer(false).build()).parse(ServerPolicy.newBuilder()).blockedWords)
        assertFalse("darn" in rest(Get, "/v1/auth/policy").bodyAsText())

        rest(Put, "/v1/me", alice, UpdateMe.newBuilder().setLocale("ko").build())
        val refused = plain(id, message("well, DARN"))
        assertEquals(Error.Code.INVALID, refused.error.code)
        assertEquals("이 서버에서 사용할 수 없는 단어가 포함되어 있습니다.", refused.error.message)
        val fine = plain(id, message("darning socks")).sendResult.seq
        assertTrue(fine > old)
        assertTrue(plain(id, edit(fine, "나쁜말")).hasError())
        assertTrue(plain(id, edit(fine, "socks")).hasSendResult())
        assertTrue(create("나쁜말방").hasError())
        assertTrue(create("secret darn", encrypted = true).hasError())
        assertTrue(a.request(ClientFrame.newBuilder().setUpdateConversation(UpdateConversation.newBuilder().setConversationId(id).setTopic("darn"))).hasError())
        assertEquals(400, rest(Put, "/v1/workspaces/$ws", alice, UpdateWorkspace.newBuilder().setDescription("darn").build()).status.value)
        assertEquals(400, rest(Post, "/v1/workspaces", alice, CreateWorkspace.newBuilder().setName("darn").build()).status.value)
        assertEquals(400, rest(Put, "/v1/workspaces/$ws/profile", bob, UpdateProfile.newBuilder().setTitle("darn").build()).status.value)
        val history = a.request(ClientFrame.newBuilder().setGetHistory(GetHistory.newBuilder().setConversationId(id))).events.eventsList
        assertTrue(history.any { it.seq == old && it.plain.message.content.text.startsWith("darn") })

        assertEquals("", block("").parse(ServerPolicy.newBuilder()).blockedWords)
        assertTrue(plain(id, message("darn")).hasSendResult())
        a.close()
    }
}
