package me.startupme.orbits

import io.ktor.http.HttpMethod
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.startupme.orbits.proto.v1.AuthResult
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.MessageDeleted
import me.startupme.orbits.proto.v1.MessageEdited
import me.startupme.orbits.proto.v1.MessagePosted
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.RemoveMember
import me.startupme.orbits.proto.v1.SearchResults
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import java.net.URLEncoder
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SearchTextTest {
    @Test
    fun `CJK becomes bigrams, other scripts words`() {
        assertEquals(setOf("pr", "리", "뷰", "리뷰", "부", "탁", "부탁"), SearchText.documentTokens("PR리뷰 부탁!"))
        assertEquals(setOf("deploying", "v2"), SearchText.documentTokens("Deploying  v2..."))
        assertEquals("'회의' & '의록'", SearchText.query("회의록"))
        assertEquals("'depl':* & '밥'", SearchText.query("Depl 밥"))
        assertEquals(setOf("full"), SearchText.documentTokens("ＦＵＬＬ")) // NFKC: full-width letters
        assertNull(SearchText.query("!!! ..."))
        assertNull(SearchText.query("a")) // one letter would match nearly everything
    }

    @Test
    fun `Japanese keeps katakana words with the long vowel mark whole`() {
        assertTrue("タワ" in SearchText.documentTokens("東京タワー") && "ワー" in SearchText.documentTokens("東京タワー"))
        assertEquals(SearchText.query("タワー"), SearchText.query("ﾀﾜｰ")) // half-width katakana
    }

    @Test
    fun `Latin accents and sharp s fold, long words index their tails`() {
        assertEquals(setOf("fur", "strasse"), SearchText.documentTokens("Für Straße"))
        assertEquals(SearchText.query("strasse"), SearchText.query("Straße"))
        assertTrue("besprechung" in SearchText.documentTokens("Projektbesprechung"))
        assertEquals(setOf("kafe"), SearchText.documentTokens("kafé")) // é is Latin
        assertEquals(setOf("кофе"), SearchText.documentTokens("Кофе")) // other scripts keep their letters
    }

    @Test
    fun `query words drop one English or German ending`() {
        mapOf("deploying" to "deploy", "deployed" to "deploy", "policies" to "polic", "running" to "run", "planned" to "plan",
            "besprechungen" to "besprechung", "hauser" to "haus", "kinder" to "kind", "user" to "user", "speed" to "speed", "status" to "statu")
            .forEach { (word, stem) -> assertEquals(stem, SearchText.stem(word), word) }
    }
}

class SearchTest {
    private val ids = AtomicLong(500_000)

    private suspend fun ApplicationTestBuilder.rpc(who: AuthResult, f: ClientFrame.Builder) =
        rest(HttpMethod.Post, "/v1/rpc", who.token, f.setReqId(1).build()).parse(ServerFrame.newBuilder()).build()

    private suspend fun ApplicationTestBuilder.send(who: AuthResult, conv: Long, plain: Plain.Builder) =
        rpc(who, ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(conv).setClientMsgId(ids.incrementAndGet()).setPlain(plain))).sendResult.seq

    private fun text(t: String) = Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText(t)))

    private suspend fun ApplicationTestBuilder.search(who: AuthResult, query: String, extra: String = ""): SearchResults {
        currentServices!!.search.catchUp()
        return rest(HttpMethod.Get, "/v1/search?query=${URLEncoder.encode(query, Charsets.UTF_8)}$extra", who.token).parse(SearchResults.newBuilder()).build()
    }

    private suspend fun ApplicationTestBuilder.texts(who: AuthResult, query: String) = search(who, query).hitsList.map { it.content.text }

    private suspend fun ApplicationTestBuilder.channel(t: Team, owner: AuthResult, vararg members: Long) = rpc(owner, ClientFrame.newBuilder()
        .setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id).addAllMemberIds(members.toList())
            .apply { if (members.isEmpty()) setKind(Conversation.Kind.CHANNEL).setName("notes-${ids.incrementAndGet()}") else setKind(Conversation.Kind.GROUP) }))
        .conversations.getConversations(0).id

    @Test
    fun `send commits while the index is locked and the worker catches up after release`() = orbitsTest {
        val t = team("alice")
        val alice = t["alice"]
        val id = channel(t, alice)
        val seq = DriverManager.getConnection(System.getenv("ORBITS_TEST_DB_URL"), "orbits", "orbits").use { lock ->
            lock.autoCommit = false
            lock.createStatement().use { it.execute("lock table search_docs in access exclusive mode") }
            try {
                withContext(Dispatchers.IO) {
                    withTimeout(5000) {
                        assertTrue(send(alice, id, text("first")) > 0)
                        lock.createStatement().use { stmt ->
                            while (!stmt.executeQuery("select exists(select 1 from pg_locks where relation='search_docs'::regclass and not granted)").use { it.next(); it.getBoolean(1) }) delay(20)
                        }
                        send(alice, id, text("asynchronous"))
                    }
                }
            } finally {
                lock.rollback()
            }
        }
        assertTrue(seq > 0)
        val search = currentServices!!.search
        val me = Principal(alice.user, alice.deviceId)
        withContext(Dispatchers.IO) {
            withTimeout(5000) {
                while (search.search(me, Search.Query("asynchronous")).hitsCount != 1) delay(20)
            }
        }
        send(alice, id, Plain.newBuilder().setDelete(MessageDeleted.newBuilder().setTargetSeq(seq)))
        assertEquals(0, search.search(me, Search.Query("asynchronous")).hitsCount)
    }

    @Test
    fun `finds Korean inside words and English by prefix, only where the caller is`() = orbitsTest {
        val t = team("alice", "bob", "carol")
        val (alice, bob, carol) = Triple(t["alice"], t["bob"], t["carol"])
        val conv = channel(t, alice, bob.user.id)
        send(alice, conv, text("내일 회의록을 공유할게요"))
        send(bob, conv, text("Deploying v2 today"))
        send(alice, conv, text("PR리뷰 부탁드려요"))

        assertEquals(listOf("내일 회의록을 공유할게요"), texts(alice, "회의"))
        assertEquals(listOf("내일 회의록을 공유할게요"), texts(bob, "회의록"))
        assertEquals(listOf("내일 회의록을 공유할게요"), texts(bob, "공유"))
        assertEquals(emptyList(), texts(bob, "회식"))
        assertEquals(listOf("Deploying v2 today"), texts(alice, "depl"))
        assertEquals(listOf("Deploying v2 today"), texts(alice, "today deploy"))
        assertEquals(emptyList(), texts(alice, "deploy tomorrow"))
        assertEquals(listOf("PR리뷰 부탁드려요"), texts(alice, "pr 리뷰"))
        assertEquals(emptyList(), texts(carol, "회의")) // not a member
        assertEquals(1, search(alice, "deploy", "&sender_id=${bob.user.id}").hitsCount)
        assertEquals(0, search(alice, "deploy", "&sender_id=${alice.user.id}").hitsCount)

        rpc(bob, ClientFrame.newBuilder().setRemoveMember(RemoveMember.newBuilder().setConversationId(conv).setUserId(bob.user.id)))
        assertEquals(emptyList(), texts(bob, "회의")) // left: no longer searchable for him
        assertEquals(400, rest(HttpMethod.Get, "/v1/search?query=%21%21", alice.token).status.value)
    }

    @Test
    fun `English, German and Japanese`() = orbitsTest {
        val t = team("alice")
        val alice = t["alice"]
        val conv = channel(t, alice)
        listOf("We deployed the new policy", "I'll run the job", "Morgen ist die Projektbesprechung", "Die Häuser an der Straße für alle",
            "東京タワーに行きました", "明日の会議資料を共有します").forEach { send(alice, conv, text(it)) }
        assertEquals(listOf("We deployed the new policy"), texts(alice, "deploying"))
        assertEquals(listOf("We deployed the new policy"), texts(alice, "policies"))
        assertEquals(listOf("I'll run the job"), texts(alice, "running"))
        assertEquals(listOf("Morgen ist die Projektbesprechung"), texts(alice, "Besprechungen"))
        assertEquals(listOf("Die Häuser an der Straße für alle"), texts(alice, "strasse haus fur"))
        assertEquals(listOf("東京タワーに行きました"), texts(alice, "タワー"))
        assertEquals(listOf("東京タワーに行きました"), texts(alice, "行き"))
        assertEquals(listOf("明日の会議資料を共有します"), texts(alice, "会議 共有"))
    }

    @Test
    fun `edits replace and deletes remove, and results page newest first`() = orbitsTest {
        val t = team("alice")
        val alice = t["alice"]
        val conv = channel(t, alice)
        val seq = send(alice, conv, text("first draft of the plan"))
        send(alice, conv, Plain.newBuilder().setEdit(MessageEdited.newBuilder().setTargetSeq(seq).setContent(Content.newBuilder().setText("final plan"))))
        assertEquals(emptyList(), texts(alice, "draft"))
        val hit = search(alice, "final").hitsList.single()
        assertTrue(hit.edited)
        assertEquals("first draft of the plan", hit.event.plain.message.content.text) // the event as sent stays visible
        send(alice, conv, Plain.newBuilder().setDelete(MessageDeleted.newBuilder().setTargetSeq(seq)))
        assertEquals(emptyList(), texts(alice, "plan"))

        repeat(3) { send(alice, conv, text("standup note $it")) }
        val first = search(alice, "standup", "&limit=2")
        assertEquals(listOf("standup note 2", "standup note 1"), first.hitsList.map { it.content.text })
        val rest = search(alice, "standup", "&limit=2&cursor=${first.nextCursor}")
        assertEquals(listOf("standup note 0"), rest.hitsList.map { it.content.text })
        assertEquals("", rest.nextCursor)
    }

    @Test
    fun `switched off it indexes nothing, and switched on it catches up`() = orbitsTest(Settings(search = false)) {
        val t = team("alice")
        val alice = t["alice"]
        val conv = channel(t, alice)
        val seq = send(alice, conv, text("written while search was off"))
        send(alice, conv, Plain.newBuilder().setEdit(MessageEdited.newBuilder().setTargetSeq(seq).setContent(Content.newBuilder().setText("edited while off"))))
        assertEquals(400, rest(HttpMethod.Get, "/v1/search?query=off", alice.token).status.value)

        val on = Search(currentServices!!.db, enabled = true)
        on.catchUp()
        val me = Principal(alice.user, alice.deviceId)
        assertEquals(listOf("edited while off"), on.search(me, Search.Query("edited")).hitsList.map { it.content.text })
        assertEquals(0, on.search(me, Search.Query("written")).hitsCount)
    }
}
