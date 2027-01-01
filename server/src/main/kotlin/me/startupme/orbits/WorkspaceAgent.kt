package me.startupme.orbits

import me.startupme.orbits.db.Tables.CONVERSATIONS as C
import me.startupme.orbits.db.Tables.EVENTS as E
import me.startupme.orbits.db.Tables.MEMBERS as M
import me.startupme.orbits.db.Tables.SERVER_POLICY as S
import me.startupme.orbits.db.Tables.USER_BLOCKS as B
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.Tables.WORKSPACES as WS
import me.startupme.orbits.db.Tables.WORKSPACE_RECAPS as R
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.ConversationRecap
import me.startupme.orbits.proto.v1.Event
import me.startupme.orbits.proto.v1.RecapHighlight
import me.startupme.orbits.proto.v1.WorkspaceBrief
import org.jooq.DSLContext
import org.jooq.impl.DSL

internal fun serverAgentSince(dsl: DSLContext): Long = dsl.select(S.WORKSPACE_AGENT_SINCE).from(S).fetchSingle().value1()

/** When both the server and this workspace had turned the agent on; zero while either is off. Nothing older is used. */
internal fun workspaceAgentSince(dsl: DSLContext, workspace: Long): Long {
    val server = serverAgentSince(dsl)
    val own = dsl.select(WS.AGENT_SINCE).from(WS).where(WS.ID.eq(workspace)).fetchOne()?.value1() ?: 0L
    return if (server == 0L || own == 0L) 0L else maxOf(server, own)
}

/** Generated text and its references go at once; sources stay. */
internal fun forgetRecaps(dsl: DSLContext, workspace: Long) {
    dsl.deleteFrom(R).where(R.CONVERSATION_ID.`in`(dsl.select(C.ID).from(C).where(C.WORKSPACE_ID.eq(workspace)))).execute()
}

/** One read-only briefing per workspace. Rank locally, never post a private summary to a shared destination. */
class WorkspaceBriefs internal constructor(private val db: Db, private val outbox: Outbox, private val model: ServerModel) {
    init {
        outbox.handle(Outbox.Kind.RECAP) { job, _ ->
            if (job.attempts == 1 && now() - job.createdAt < 120_000) {
                val (revision, through, at) = Outbox.unpack(job.payload).map(String::toLong)
                generate(job.target, revision, through, at)
            }
            Outbox.Outcome.DONE
        }
    }

    private val eligible = C.KIND.`in`(Conversation.Kind.CHANNEL_VALUE.toShort(), Conversation.Kind.GROUP_VALUE.toShort())
        .and(C.DM_KEY.isNull).and(C.ARCHIVED.isFalse).and(C.E2EE.isFalse)
    private val publicChannel = eligible.and(C.KIND.eq(Conversation.Kind.CHANNEL_VALUE.toShort()))
    private val signal = Regex("decision|agreed|deadline|urgent|blocked|incident|action item|결정|확정|마감|긴급|장애|기한|決定|期限|緊急|障害|beschluss|frist|dringend|störung", RegexOption.IGNORE_CASE)
    private val whitespace = Regex("\\s+")
    private fun cutoff(since: Long) = maxOf(since, now() - 86_400_000L)
    private fun excerpt(event: Event): String {
        val text = if (event.plain.hasEdit()) event.plain.edit.content.text else event.plain.message.content.text
        val line = text.trim().replace(whitespace, " ")
        return if (line.length <= 180) line else line.take(179).trimEnd { it.isHighSurrogate() } + "…"
    }

    // A repeated topic, a decision or a message that drew replies is more useful than the last three lines.
    private fun rank(events: List<Event>, limit: Int): Pair<Int, ConversationRecap> {
        val edits = events.filter { it.plain.hasEdit() }.associateBy { it.plain.edit.targetSeq }
        val replies = events.map { it.plain.message }.flatMap { listOf(it.threadRootSeq, it.replyToSeq) }.groupingBy { it }.eachCount()
        val rows = events.filter { it.plain.hasMessage() }.map { it to excerpt(edits[it.seq] ?: it) }
            .filter { it.second.isNotBlank() }.distinctBy { it.second }
        val terms = rows.associate { (e, text) -> e.seq to SearchText.documentTokens(text).filter { it.length > 1 } }
        val frequency = terms.values.flatten().groupingBy { it }.eachCount()
        val ranked = rows.map { (event, text) ->
            val shared = terms.getValue(event.seq).count { frequency.getValue(it) > 1 }.coerceAtMost(6)
            val score = shared + (replies[event.seq] ?: 0).coerceAtMost(5) * 3 + (if (signal.containsMatchIn(text)) 10 else 0) +
                (if (event.plain.message.content.mentionsCount > 0) 3 else 0) + minOf(text.length / 24, 3)
            score to event
        }.sortedWith(compareByDescending<Pair<Int, Event>> { it.first }.thenByDescending { it.second.seq }).take(limit)
        val recap = ConversationRecap.newBuilder()
        for ((_, event) in ranked) recap.addHighlights(RecapHighlight.newBuilder().setSeq(event.seq)
            .setThreadRootSeq(event.plain.message.threadRootSeq).setSourceSeq(edits[event.seq]?.seq ?: event.seq))
        return ranked.take(3).sumOf { it.first + 1 } to recap.build()
    }

    suspend fun refresh() {
        val ids = db.tx { dsl ->
            val since = serverAgentSince(dsl)
            if (since == 0L) return@tx null
            val own = DSL.greatest(WS.AGENT_SINCE, DSL.value(since))
            dsl.select(C.ID).from(C).join(WS).on(WS.ID.eq(C.WORKSPACE_ID)).leftJoin(R).on(R.CONVERSATION_ID.eq(C.ID))
                .where(eligible, WS.AGENT_SINCE.gt(0L), C.LAST_ACTIVITY_AT.ge(DSL.greatest(own, DSL.value(cutoff(since)))), C.LAST_SEQ.gt(0L),
                    R.THROUGH_SEQ.isNull.or(R.THROUGH_SEQ.lt(C.LAST_SEQ)).or(R.UPDATED_AT.lt(own)))
                .orderBy(R.UPDATED_AT.asc().nullsFirst(), C.LAST_ACTIVITY_AT.desc()).limit(24).fetch(C.ID)
        } ?: return
        for (id in ids) db.tx { dsl ->
            val external = dsl.select(S.LLM_SINCE).from(S).fetchSingle().value1()
            val (through, kind, workspace) = dsl.select(C.LAST_SEQ, C.KIND, C.WORKSPACE_ID).from(C).where(C.ID.eq(id), eligible).forKeyShare().fetchOne() ?: return@tx
            val since = workspaceAgentSince(dsl, workspace)
            if (since == 0L) return@tx
            val events = dsl.select(E.PAYLOAD).from(E).join(USERS).on(USERS.ID.eq(E.SENDER_ID))
                .where(E.CONVERSATION_ID.eq(id), E.SEQ.le(through), E.CREATED_AT.ge(cutoff(since)), USERS.IS_BOT.isFalse)
                .orderBy(E.SEQ.desc()).limit(64).fetch(E.PAYLOAD).asReversed().map(Event::parseFrom)
            val summarize = external > 0 && kind.toInt() == Conversation.Kind.CHANNEL_VALUE
            val (score, refs) = rank(events, if (summarize) 12 else 3)
            val inputAt = if (!summarize) 0L else {
                val bySeq = events.associateBy { it.seq }
                val sources = refs.highlightsList.filter { bySeq.getValue(it.seq).createdAt >= external }
                if (sources.size < 2) 0L else sources.maxOf { bySeq.getValue(it.sourceSeq).createdAt }
            }
            val at = now()
            dsl.insertInto(R, R.CONVERSATION_ID, R.THROUGH_SEQ, R.UPDATED_AT, R.IMPORTANCE, R.HIGHLIGHTS, R.LLM_INPUT_AT)
                .values(id, through, at, score, refs.toByteArray(), inputAt).onConflict(R.CONVERSATION_ID).doUpdate()
                .set(R.THROUGH_SEQ, through).set(R.UPDATED_AT, at).set(R.IMPORTANCE, score).set(R.HIGHLIGHTS, refs.toByteArray())
                .set(R.LLM_INPUT_AT, inputAt)
                .setNull(R.LLM_SUMMARY).where(R.THROUGH_SEQ.lt(through).or(R.UPDATED_AT.lt(since))).execute()
        }
        enqueueSummary()
    }

    // Claim at most one changed public channel per 15 seconds across all cores. Reads never initiate inference.
    private suspend fun enqueueSummary() = db.tx { dsl ->
        val at = now()
        val (since, external, revision) = dsl.select(S.WORKSPACE_AGENT_SINCE, S.LLM_SINCE, S.LLM_SUMMARY_REVISION).from(S)
            .where(S.WORKSPACE_AGENT_SINCE.gt(0L), S.LLM_SINCE.gt(0L), S.LLM_LAST_AT.le(at - 15_000)).forUpdate().fetchOne() ?: return@tx
        val from = cutoff(maxOf(since, external))
        val (id, through) = dsl.select(C.ID, C.LAST_SEQ).from(C).join(R).on(R.CONVERSATION_ID.eq(C.ID)).join(WS).on(WS.ID.eq(C.WORKSPACE_ID))
            .where(publicChannel, WS.AGENT_SINCE.gt(0L), R.LLM_INPUT_AT.ge(from), R.LLM_INPUT_AT.ge(WS.AGENT_SINCE), R.THROUGH_SEQ.eq(C.LAST_SEQ),
                R.LLM_ATTEMPT_AT.lt(R.LLM_INPUT_AT), R.LLM_ATTEMPT_AT.le(at - 900_000))
            .orderBy(R.LLM_ATTEMPT_AT.asc(), R.IMPORTANCE.desc()).limit(1).fetchOne() ?: return@tx
        if (dsl.update(R).set(R.LLM_ATTEMPT_AT, at).where(R.CONVERSATION_ID.eq(id), R.THROUGH_SEQ.eq(through)).execute() == 0) return@tx
        dsl.update(S).set(S.LLM_LAST_AT, at).setNull(S.LLM_LAST_OK).execute()
        outbox.enqueue(dsl, Outbox.Kind.RECAP, id, Outbox.pack(revision.toString(), through.toString(), at.toString()))
    }

    private class Snapshot(val id: Long, val through: Long, bytes: ByteArray, val name: String = "", val summary: ByteArray? = null) {
        val refs = ConversationRecap.parseFrom(bytes).highlightsList
        fun binding(revision: Long, input: String) = "$revision:$id:$through:$input"
    }

    private fun events(dsl: DSLContext, rows: List<Snapshot>, from: Long, viewer: Long? = null): Map<Pair<Long, Long>, Event> {
        val query = dsl.select(E.PAYLOAD).from(E).where(E.CREATED_AT.ge(from), DSL.or(rows.map { row ->
            E.CONVERSATION_ID.eq(row.id).and(E.SEQ.`in`(row.refs.flatMap { listOf(it.seq, it.sourceSeq) }))
        }))
        if (viewer != null) query.andExists(dsl.selectOne().from(M).where(M.USER_ID.eq(viewer), M.CONVERSATION_ID.eq(E.CONVERSATION_ID)))
            .andNotExists(dsl.selectOne().from(B).where(B.BLOCKER_ID.eq(viewer), B.BLOCKED_ID.eq(E.SENDER_ID)))
        return query.fetch(E.PAYLOAD).map(Event::parseFrom).associateBy { it.conversationId to it.seq }
    }

    private fun visible(row: Snapshot, events: Map<Pair<Long, Long>, Event>, from: Long) = row.refs.mapNotNull { ref ->
        val original = events[row.id to ref.seq] ?: return@mapNotNull null
        val source = events[row.id to ref.sourceSeq] ?: return@mapNotNull null
        if (original.createdAt < from || !original.plain.hasMessage() || (source.seq != ref.seq && source.plain.edit.targetSeq != ref.seq)) null
        else ref.toBuilder().setText(excerpt(source)).build()
    }

    private fun transcript(messages: List<RecapHighlight>) = toJson(messages.sortedBy { it.seq }.map { it.text })

    private suspend fun generate(id: Long, revision: Long, through: Long, at: Long) {
        val (policy, row, input) = db.tx { dsl ->
            val policy = dsl.selectFrom(S).where(S.LLM_SUMMARY_REVISION.eq(revision), S.LLM_SINCE.gt(0L), S.WORKSPACE_AGENT_SINCE.gt(0L))
                .fetchOne() ?: return@tx null
            val (bytes, workspace) = dsl.select(R.HIGHLIGHTS, C.WORKSPACE_ID).from(R).join(C).on(C.ID.eq(R.CONVERSATION_ID))
                .where(publicChannel, C.ID.eq(id), C.LAST_SEQ.eq(through), R.THROUGH_SEQ.eq(through), R.LLM_ATTEMPT_AT.eq(at))
                .fetchOne() ?: return@tx null
            val since = workspaceAgentSince(dsl, workspace)
            if (since == 0L) return@tx null
            val row = Snapshot(id, through, bytes)
            val from = cutoff(maxOf(since, policy.llmSince))
            val messages = visible(row, events(dsl, listOf(row), from), from)
            Triple(policy, row, if (messages.size >= 2) transcript(messages) else null)
        } ?: return
        val sealed = input?.let { model.summarize(policy, it, row.binding(revision, it)) }
        db.tx { dsl ->
            val last = dsl.select(S.LLM_LAST_AT).from(S).where(S.LLM_SUMMARY_REVISION.eq(revision), S.WORKSPACE_AGENT_SINCE.eq(policy.workspaceAgentSince))
                .forUpdate().fetchOne(S.LLM_LAST_AT) ?: return@tx
            if (last == at) dsl.update(S).set(S.LLM_LAST_OK, sealed != null).execute()
            if (sealed != null) dsl.update(R).set(R.LLM_SUMMARY, sealed).where(R.CONVERSATION_ID.eq(id), R.THROUGH_SEQ.eq(through),
                R.LLM_ATTEMPT_AT.eq(at)).andExists(dsl.selectOne().from(C).where(C.ID.eq(id), publicChannel, C.LAST_SEQ.eq(through))).execute()
        }
    }

    suspend fun cleanup() = db.tx { dsl ->
        dsl.update(R).setNull(R.LLM_SUMMARY).where(R.LLM_SUMMARY.isNotNull, R.UPDATED_AT.lt(cutoff(0))).execute()
    }

    suspend fun read(p: Principal, workspace: Long): WorkspaceBrief = db.tx { dsl ->
        requireWorkspaceMember(dsl, workspace, p.userId)
        val (external, revision) = dsl.select(S.LLM_SINCE, S.LLM_SUMMARY_REVISION).from(S).fetchSingle()
        val since = workspaceAgentSince(dsl, workspace)
        if (p.user.isBot || since == 0L) throw forbidden("workspace agent unavailable")
        val from = cutoff(since)
        val brief = WorkspaceBrief.newBuilder().setExternalSummaries(external > 0)
        val rows = dsl.select(C.ID, C.NAME, R.HIGHLIGHTS, R.THROUGH_SEQ, R.LLM_SUMMARY).from(C).join(M).on(M.CONVERSATION_ID.eq(C.ID))
            .join(R).on(R.CONVERSATION_ID.eq(C.ID)).where(eligible, C.WORKSPACE_ID.eq(workspace), M.USER_ID.eq(p.userId),
                R.IMPORTANCE.gt(0), R.UPDATED_AT.ge(from), R.THROUGH_SEQ.eq(C.LAST_SEQ))
            .orderBy(R.IMPORTANCE.desc(), C.LAST_ACTIVITY_AT.desc()).limit(12).fetch { (id, name, bytes, through, summary) ->
                Snapshot(id, through, bytes, name, summary)
            }
        if (rows.isEmpty()) return@tx brief.build()
        val events = events(dsl, rows, from, p.userId)
        for (row in rows) {
            val highlights = visible(row, events, from)
            if (highlights.isEmpty()) continue
            val recap = ConversationRecap.newBuilder().setConversationId(row.id).setName(row.name)
            val sources = if (external > 0 && row.summary != null) visible(row, events, maxOf(from, external)) else emptyList()
            if (sources.size >= 2) model.summary(row.binding(revision, transcript(sources)), row.summary)?.let { recap.summary = it }
            recap.addAllHighlights((if (recap.summary.isEmpty()) highlights else sources).take(3))
            brief.addRecaps(recap)
        }
        brief.build()
    }
}
