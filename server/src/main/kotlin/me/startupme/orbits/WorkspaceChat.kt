package me.startupme.orbits

import java.time.Instant
import kotlinx.coroutines.sync.Semaphore
import me.startupme.orbits.db.Tables.CONVERSATIONS as C
import me.startupme.orbits.db.Tables.EVENTS as E
import me.startupme.orbits.db.Tables.MEMBERS as M
import me.startupme.orbits.db.Tables.OUTBOX as O
import me.startupme.orbits.db.Tables.SEARCH_DOCS as D
import me.startupme.orbits.db.Tables.SERVER_POLICY as S
import me.startupme.orbits.db.Tables.USER_BLOCKS as B
import me.startupme.orbits.db.Tables.USERS as U
import me.startupme.orbits.db.Tables.WORKSPACE_ASSISTANTS as A
import me.startupme.orbits.db.Tables.WORKSPACE_MEMBERS as W
import me.startupme.orbits.db.Tables.WORKSPACE_PROFILES as P
import me.startupme.orbits.db.tables.records.ConversationsRecord
import me.startupme.orbits.db.tables.records.ServerPolicyRecord
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.Event
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.StreamCancel
import me.startupme.orbits.proto.v1.StreamStart
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Row2
import org.jooq.impl.DSL

internal fun workspaceAssistant(dsl: DSLContext, c: ConversationsRecord): Principal? =
    dsl.select(U.asterisk(), A.DEVICE_ID).from(A).join(U).on(U.ID.eq(A.USER_ID))
        .join(M).on(M.USER_ID.eq(A.USER_ID), M.CONVERSATION_ID.eq(c.id))
        .where(A.WORKSPACE_ID.eq(c.workspaceId), U.DELETED_AT.isNull, U.SUSPENDED_AT.isNull)
        .fetchOne { Principal(it.into(U).toProto(), it[A.DEVICE_ID], c.workspaceId) }

private fun questionJob(dm: Long, stream: Long) = O.ID.eq(stream).and(O.TARGET.eq(dm)).and(O.KIND.eq(Outbox.Kind.QUESTION.id))

// Stop and the final DM append compete for the same job, even on different cores.
internal fun finishQuestion(dsl: DSLContext, dm: Long, stream: Long) =
    dsl.deleteFrom(O).where(questionJob(dm, stream)).execute() == 1

/** The assistant never joins a channel. Every lookup runs as the human asking in this one DM. */
internal class WorkspaceChat(
    private val db: Db, private val hub: Hub, outbox: Outbox, private val timeline: Timeline,
    private val model: ServerModel, private val settings: Settings,
) {
    private val capacity = Semaphore(3)
    private val calls = TokenBucket(0.5, 5.0)
    private val citation = Regex("""\[(\d+)]""")
    private val directory = Regex("\\b(members?|people|team|directory)\\b|멤버|회원|구성원|몇\\s*명|팀원|メンバー|何人|mitglied|mitarbeiter", RegexOption.IGNORE_CASE)
    private val link = Regex("""(?i)(?:[a-z]{2,12}://|mailto:|\b[a-z0-9-]+\.[a-z]{2,}\b)\S*""")
    private val domain = Regex("""(?i)[a-z0-9-]+(?:\.[a-z0-9-]+)*\.[a-z]{2,}""")
    private val whitespace = Regex("\\s+")
    private val recent = Regex("recent|latest|recap|summary|today|yesterday|happened|최근|요약|오늘|어제|주요|근황|이번 주|最近|今日|要約|heute|neueste|zusammenfass", RegexOption.IGNORE_CASE)
    private val words = Regex("""[\p{L}\p{N}_.-]{2,64}""")
    private val filler = setOf("the", "is", "in", "to", "and", "do", "has", "for", "of", "what", "who", "when", "was", "did", "our", "about", "can", "you", "me", "tell", "알려줘", "알려주세요", "누가", "언제", "누구야", "우리", "뭐야", "좀")

    init {
        outbox.handle(Outbox.Kind.QUESTION) { job, _ ->
            if (job.attempts == 1 && now() - job.createdAt < 120_000)
                respond(job.target, Outbox.unpack(job.payload).single().toLong(), job.id)
            Outbox.Outcome.DONE
        }
    }

    private data class Source(val channel: String, val author: String, val text: String, val event: Event) {
        fun link(base: String): String {
            val root = event.plain.message.threadRootSeq
            return "${base.trimEnd('/')}/?c=${event.conversationId}&seq=${event.seq}" + if (root > 0) "&thread=$root" else ""
        }
    }

    private data class Evidence(val search: WorkspaceSearch?, val count: Int?, val people: List<String>, val sources: List<Source> = emptyList(),
                                val channels: List<String>? = null, val truncated: Boolean = false) {
        fun output() = toJson(mapOf("activeMemberCount" to count, "members" to people.takeIf { count != null },
            "channels" to channels, "truncated" to truncated.takeIf { it },
            "messages" to sources.takeIf { search?.messages == true && channels == null }?.mapIndexed { index, source ->
                mapOf("number" to index + 1, "channel" to source.channel, "author" to source.author,
                    "time" to Instant.ofEpochMilli(source.event.createdAt).toString(), "text" to source.text)
            }))
    }

    private data class Turn(val agent: Principal, val trigger: Event, val locale: String, val external: Boolean, val from: Long,
                            val policy: ServerPolicyRecord, val question: String, val previous: List<String>) {
        val viewer get() = trigger.senderId
        val root get() = trigger.plain.message.threadRootSeq

        fun input() = toJson(mapOf("asOf" to Instant.ofEpochMilli(trigger.createdAt).toString(), "question" to question, "earlierQuestions" to previous))

        fun sameChat(other: Turn) = agent == other.agent && trigger == other.trigger && policy.workspaceAgentSince == other.policy.workspaceAgentSince

        fun canAnswer(other: Turn) = sameChat(other) && external && other.external && previous == other.previous &&
            policy.llmAnswersSince == other.policy.llmAnswersSince && policy.llmBaseUrl == other.policy.llmBaseUrl &&
            policy.llmModel == other.policy.llmModel && policy.llmKey.contentEquals(other.policy.llmKey)
    }

    private fun humans(ws: Long, viewer: Long) = W.WORKSPACE_ID.eq(ws).and(U.IS_BOT.isFalse).and(U.SUSPENDED_AT.isNull).and(U.DELETED_AT.isNull)
        .andNotExists(DSL.selectOne().from(B).where(blockedPair(viewer, U.ID)))

    private fun String.clip(n: Int) = take(n).trimEnd { it.isHighSurrogate() }.trim().replace(whitespace, " ")

    private fun lookup(dsl: DSLContext, dm: Long, seq: Long): Turn? {
        val policy = dsl.selectFrom(S).where(S.WORKSPACE_AGENT_SINCE.gt(0L)).fetchOne() ?: return null
        val c = dsl.selectFrom(C).where(C.ID.eq(dm), C.KIND.eq(Conversation.Kind.DM_VALUE.toShort()), C.ARCHIVED.isFalse, C.E2EE.isFalse)
            .fetchOne() ?: return null
        // From here on "since" is this workspace's own window, not the server's. The record is never stored.
        policy.workspaceAgentSince = workspaceAgentSince(dsl, c.workspaceId).also { if (it == 0L) return null }
        val agent = workspaceAssistant(dsl, c) ?: return null
        val trigger = dsl.select(E.PAYLOAD).from(E).where(E.CONVERSATION_ID.eq(dm), E.SEQ.eq(seq), E.CREATED_AT.ge(policy.workspaceAgentSince))
            .fetchOne(E.PAYLOAD)?.let(Event::parseFrom) ?: return null
        if (!trigger.plain.hasMessage() || now() - trigger.createdAt > 120_000) return null
        val viewer = trigger.senderId
        val ws = c.workspaceId
        val members = W.join(U).on(U.ID.eq(W.USER_ID))
        val user = dsl.select(U.LOCALE, U.EXTERNAL_ANSWERS).from(members).join(M).on(M.USER_ID.eq(U.ID), M.CONVERSATION_ID.eq(dm))
            .where(humans(ws, viewer), U.ID.eq(viewer)).fetchOne() ?: return null
        if (blocks(dsl, viewer, agent.userId) || blocks(dsl, agent.userId, viewer)) return null
        val msg = trigger.plain.message
        val window = maxOf(policy.workspaceAgentSince, policy.llmAnswersSince)
        val external = policy.llmAnswersSince > 0 && msg.workspaceAnswersSince == window && trigger.createdAt >= window &&
            user.value2() == answersProvider(policy.llmBaseUrl)
        val from = if (external) window else policy.workspaceAgentSince
        val root = msg.threadRootSeq
        // Never replay generated answers (their sources may no longer be visible), local-only or edited questions.
        val questions = dsl.select(E.PAYLOAD).from(E).where(E.CONVERSATION_ID.eq(dm), E.SENDER_ID.eq(viewer), E.SEQ.le(seq),
            E.CREATED_AT.ge(maxOf(from, trigger.createdAt - 3_600_000)), E.TARGET_SEQ.isNull,
            if (root == 0L) E.THREAD_ROOT_SEQ.isNull else E.THREAD_ROOT_SEQ.eq(root).or(E.SEQ.eq(root)))
            .orderBy(E.SEQ.desc()).limit(3).fetch(E.PAYLOAD).map(Event::parseFrom)
        val changed = dsl.select(E.PAYLOAD).from(E).where(E.CONVERSATION_ID.eq(dm), E.TARGET_SEQ.`in`(questions.map { it.seq }))
            .limit(129).fetch(E.PAYLOAD).map(Event::parseFrom)
        if (changed.size > 128 || questions.firstOrNull() != trigger) return null
        val edited = changed.filter { it.plain.hasEdit() }.map { it.plain.edit.targetSeq }
        if (seq in edited) return null
        val question = msg.content.text.clip(2000)
        val previous = questions.drop(1).filter { it.plain.hasMessage() && it.seq !in edited && it.plain.message.workspaceAnswersSince == msg.workspaceAnswersSince }
            .map { it.plain.message.content.text.clip(240) }.asReversed()
        return Turn(agent, trigger, I18n.localeOf(user.value1()), external, from, policy, question, previous)
    }

    private fun evidence(dsl: DSLContext, turn: Turn, search: WorkspaceSearch? = null): Evidence {
        if (search?.channel != null) return posts(dsl, turn, search, search.channel)
        val ws = turn.agent.agentWorkspace
        val trigger = turn.trigger
        val from = turn.from
        val humans = humans(ws, turn.viewer)
        val members = W.join(U).on(U.ID.eq(W.USER_ID))
        val question = search?.query ?: turn.question
        fun terms(text: String) = words.findAll(text.lowercase()).map { it.value }.filterNot { it in filler }.distinct().take(12).joinToString(" ")
        val current = terms(question)
        fun tokens(text: String) = SearchText.documentTokens(text).filter { it.length > 1 }.map(SearchText::stem).distinct()
        val tokens = tokens(current).take(24)
        val last = if (search != null || question.isBlank()) "" else terms(turn.previous.lastOrNull().orEmpty())
        val prior = tokens(last).filterNot { it in tokens }.take(8)
        fun score(text: String): Int {
            val lower = text.lowercase()
            return tokens.count { it in lower } * 4 + prior.count { it in lower }
        }
        val count = if (search?.members == false) null else dsl.fetchCount(dsl.selectOne().from(members).where(humans))
        val name = DSL.coalesce(DSL.nullif(P.DISPLAY_NAME, ""), U.DISPLAY_NAME)
        val match = DSL.or((tokens + prior).map { U.HANDLE.containsIgnoreCase(it).or(name.containsIgnoreCase(it)).or(P.TITLE.containsIgnoreCase(it)) })
        val roster = if (search == null) directory.containsMatchIn(question) else question.isEmpty()
        val people = if (count == null) emptyMap() else dsl.select(U.ID, U.HANDLE, name, P.TITLE).from(members)
            .leftJoin(P).on(P.WORKSPACE_ID.eq(W.WORKSPACE_ID), P.USER_ID.eq(W.USER_ID))
            .where(humans, if (roster) DSL.trueCondition() else match).orderBy(DSL.`when`(match, 0).otherwise(1), U.ID).limit(32)
            .fetch { (id, handle, display, title) -> id to listOfNotNull("@$handle", display, title).filter { it.isNotBlank() }.joinToString(" · ").clip(200) }
            .sortedByDescending { score(it.second) }.let { rows -> rows.filter { score(it.second) > 0 }.ifEmpty { if (roster) rows else emptyList() } }
            .take(10).toMap()
        val result = Evidence(search, count, people.values.toList())
        if (search?.messages == false) return result

        // Combine indexed matches with the live tail so questions work before indexing and with search disabled.
        val readable = readable(ws, turn.viewer)
        val query = SearchText.query("$current $last", matchAny = true)
        val hits = if (settings.search && query != null) dsl.select(D.CONVERSATION_ID, D.SEQ).from(D).join(channels).on(C.ID.eq(D.CONVERSATION_ID))
            .join(members).on(U.ID.eq(D.SENDER_ID))
            .where(readable, humans, D.WORKSPACE_ID.eq(ws), D.CREATED_AT.between(from, trigger.createdAt), matchesSearch(query))
            .orderBy(D.CREATED_AT.desc(), D.CONVERSATION_ID, D.SEQ.desc()).limit(48).fetch().map { DSL.row(it.value1(), it.value2()) } else emptyList()
        val eligible = eligible(turn, from)
        val active = dsl.select(C.ID).from(channels).where(readable, C.LAST_ACTIVITY_AT.ge(from))
            .orderBy(C.LAST_ACTIVITY_AT.desc(), C.ID).limit(12)
        val tail = dsl.select(E.CONVERSATION_ID, E.SEQ).from(posts).where(eligible, E.CONVERSATION_ID.`in`(active), E.SEQ.gt(C.LAST_SEQ.minus(64L)))
            .orderBy(E.CREATED_AT.desc(), E.CONVERSATION_ID, E.SEQ.desc()).limit(64).fetch().map { DSL.row(it.value1(), it.value2()) }
        val keys = (hits + tail).distinct()
        val rows = sources(dsl, eligible, keys, 360) ?: return result
        val ranked = rows.map { source ->
            val author = people[source.event.senderId] ?: source.author
            score("${source.channel} $author ${source.text}") to source
        }.sortedByDescending { it.first }
        // A terse reply ("Friday") may only match through the root ("Launch date?").
        fun thread(e: Event) = e.conversationId to (e.plain.message.threadRootSeq.takeIf { it > 0 } ?: e.seq)
        val threads = ranked.filter { it.first > 0 }.map { thread(it.second.event) }.toSet()
        val includeRecent = if (search == null) recent.containsMatchIn(question) else question.isEmpty()
        val sources = ranked.filter { includeRecent || thread(it.second.event) in threads }.take(8).map { it.second }
        return result.copy(sources = sources)
    }

    private val channels = C.join(M).on(M.CONVERSATION_ID.eq(C.ID))
    private val posts = E.join(channels).on(C.ID.eq(E.CONVERSATION_ID)).join(W.join(U).on(U.ID.eq(W.USER_ID))).on(U.ID.eq(E.SENDER_ID))

    private fun readable(ws: Long, viewer: Long) = C.WORKSPACE_ID.eq(ws).and(C.KIND.eq(Conversation.Kind.CHANNEL_VALUE.toShort())).and(C.DM_KEY.isNull)
        .and(C.E2EE.isFalse).and(C.ARCHIVED.isFalse).and(M.USER_ID.eq(viewer))

    private fun eligible(turn: Turn, from: Long) = readable(turn.agent.agentWorkspace, turn.viewer).and(humans(turn.agent.agentWorkspace, turn.viewer))
        .and(E.CREATED_AT.between(from, turn.trigger.createdAt)).and(E.TARGET_SEQ.isNull).and(E.MESSAGE.isTrue.or(E.THREAD_ROOT_SEQ.isNotNull))

    /** The latest text of these posts, newest first. Null when their edit history is too long to apply completely. */
    private fun sources(dsl: DSLContext, eligible: Condition, keys: List<Row2<Long, Long>>, clip: Int): List<Source>? {
        // A partial edit history could resurrect superseded text. Omit messages rather than guessing.
        val changes = dsl.select(E.PAYLOAD).from(E).where(DSL.row(E.CONVERSATION_ID, E.TARGET_SEQ).`in`(keys))
            .orderBy(E.SEQ).limit(513).fetch(E.PAYLOAD)
        if (changes.size > 512) return null
        val edits = changes.map(Event::parseFrom).filter { it.plain.hasEdit() }.associateBy { it.conversationId to it.plain.edit.targetSeq }
        return dsl.select(E.PAYLOAD, C.NAME, U.HANDLE).from(posts).where(eligible, DSL.row(E.CONVERSATION_ID, E.SEQ).`in`(keys))
            .orderBy(E.CREATED_AT.desc(), E.CONVERSATION_ID, E.SEQ.desc()).fetch().mapNotNull { (bytes, channel, handle) ->
                val event = Event.parseFrom(bytes)
                if (!event.plain.hasMessage()) return@mapNotNull null
                val edit = edits[event.conversationId to event.seq]
                val text = (edit?.plain?.edit?.content ?: event.plain.message.content).text.clip(clip)
                if (text.isEmpty()) null else Source(channel, "@$handle", text, event)
            }
    }

    /** The latest posts in order, from one channel this person joined or from their most recently active ones. */
    private fun posts(dsl: DSLContext, turn: Turn, search: WorkspaceSearch, name: String): Evidence {
        val joined = dsl.select(C.ID, C.NAME).from(channels).where(readable(turn.agent.agentWorkspace, turn.viewer))
            .orderBy(C.LAST_ACTIVITY_AT.desc(), C.ID).limit(200).fetch { it.value1() to it.value2() }
        val chosen = if (name.isEmpty()) joined.take(12) else joined.filter { it.second.equals(name, true) }
            .ifEmpty { joined.filter { it.second.contains(name, true) || name.contains(it.second, true) } }
        if (name.isNotEmpty() && chosen.size != 1) return Evidence(search, null, emptyList(), channels = chosen.ifEmpty { joined }.take(30).map { it.second })
        val eligible = eligible(turn, maxOf(turn.from, turn.trigger.createdAt - search.hours * 3_600_000L))
        val keys = dsl.select(E.CONVERSATION_ID, E.SEQ).from(posts).where(eligible, E.CONVERSATION_ID.`in`(chosen.map { it.first }),
            E.SEQ.gt(C.LAST_SEQ.minus(if (chosen.size == 1) 512L else 128L)))
            .orderBy(E.CREATED_AT.desc(), E.CONVERSATION_ID, E.SEQ.desc()).limit(51).fetch().map { DSL.row(it.value1(), it.value2()) }
        val rows = sources(dsl, eligible, keys.take(50), 300).orEmpty()
        return Evidence(search, null, emptyList(), rows.asReversed(), truncated = keys.size > 50)
    }

    private fun generated(answer: String, used: Evidence?): String? {
        val sources = used?.sources.orEmpty()
        val reading = used?.search?.channel != null
        val refs = citation.findAll(answer).map { it.groupValues[1].toIntOrNull() ?: 0 }.distinct().toList()
        // Clients turn bare domains into links. A summary may repeat one that a colleague wrote (app.tsx, example.com), never invent one.
        val invented = link.findAll(answer).any { found ->
            val name = domain.find(found.value)?.value
            !reading || name == null || "mailto:" in found.value.lowercase() || sources.none { it.text.contains(name, true) }
        }
        if (invented || refs.any { it !in 1..sources.size } ||
            (refs.isEmpty() && sources.isNotEmpty() && !reading)) return null
        return (listOf(answer) + refs.map { "[$it] ${sources[it - 1].link(settings.publicUrl)}" }).joinToString("\n")
    }

    private fun local(dsl: DSLContext, turn: Turn): String {
        val context = evidence(dsl, turn)
        val lines = mutableListOf<String>()
        if (directory.containsMatchIn(turn.question)) lines += I18n.t(turn.locale, "Active workspace members: {count}", "count" to checkNotNull(context.count))
        lines += context.people.take(5).map { it.replace(link, "…") }
        for (source in context.sources.take(3)) {
            val excerpt = "#${source.channel} ${source.author}: ${source.text}".replace(link, "…")
            lines += "$excerpt\n${source.link(settings.publicUrl)}"
        }
        if (lines.isEmpty()) return I18n.t(turn.locale, "I found no matching messages or members. Try a topic, a name or a job title.")
        return (listOf(I18n.t(turn.locale, "Workspace search results")) + lines).joinToString("\n")
    }

    private suspend fun respond(dm: Long, seq: Long, stream: Long) {
        val job = questionJob(dm, stream)
        val turn = db.tx { dsl -> lookup(dsl, dm, seq)?.takeIf { dsl.fetchExists(O, job) } } ?: return
        val recipients = listOf(turn.viewer)
        hub.publish(recipients, ServerFrame.newBuilder().setStreamStart(StreamStart.newBuilder().setConversationId(dm)
            .setStreamId(stream).setSenderId(turn.agent.userId).setThreadRootSeq(turn.root).setTriggerSeq(seq)).build())
        var finished = false
        try {
            var used: Evidence? = null
            val ws = turn.agent.agentWorkspace
            val answer = if (turn.external && turn.question.isNotEmpty() && calls.take(ws) && capacity.tryAcquire()) {
                try {
                    model.answer(turn.policy, turn.input()) { search ->
                        db.tx { dsl ->
                            val current = lookup(dsl, dm, seq) ?: return@tx null
                            if (!current.canAnswer(turn) || !dsl.fetchExists(O, job)) return@tx null
                            val result = evidence(dsl, current, search)
                            if (!dsl.fetchExists(O, job) || !calls.take(ws)) return@tx null
                            used = result
                            result.output()
                        }
                    }
                } finally { capacity.release() }.also { text ->
                    db.tx { it.update(S).set(S.LLM_LAST_AT, now()).set(S.LLM_LAST_OK, text != null).execute() }
                }
            } else null
            finished = db.tx { dsl ->
                if (!finishQuestion(dsl, dm, stream)) return@tx true // Stop has already notified the requester.
                val current = lookup(dsl, dm, seq) ?: return@tx false
                if (!current.sameChat(turn)) return@tx false
                val snapshot = used
                val safe = answer?.takeIf { current.canAnswer(turn) && (snapshot == null || evidence(dsl, current, snapshot.search) == snapshot) }
                    ?.let { generated(it, snapshot) }
                timeline.agentPost(dsl, current.agent, dm, current.root, safe ?: local(dsl, current), stream)
                true
            }
        } finally {
            if (!finished) hub.publish(recipients, ServerFrame.newBuilder().setStreamCancel(StreamCancel.newBuilder()
                .setConversationId(dm).setStreamId(stream)).build())
        }
    }
}
