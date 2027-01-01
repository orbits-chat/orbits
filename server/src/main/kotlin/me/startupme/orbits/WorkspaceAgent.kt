package me.startupme.orbits

import me.startupme.orbits.db.Tables.CONVERSATIONS as C
import me.startupme.orbits.db.Tables.EVENTS as E
import me.startupme.orbits.db.Tables.MEMBERS as M
import me.startupme.orbits.db.Tables.SERVER_POLICY
import me.startupme.orbits.db.Tables.USER_BLOCKS as B
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.Tables.WORKSPACE_RECAPS as R
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.ConversationRecap
import me.startupme.orbits.proto.v1.Event
import me.startupme.orbits.proto.v1.RecapHighlight
import me.startupme.orbits.proto.v1.WorkspaceBrief
import org.jooq.DSLContext
import org.jooq.impl.DSL

internal fun workspaceAgentSince(dsl: DSLContext): Long = dsl.select(SERVER_POLICY.WORKSPACE_AGENT_SINCE).from(SERVER_POLICY).fetchSingle().value1()

/** One read-only briefing per workspace. Rank locally, never post a private summary to a shared destination. */
class WorkspaceBriefs(private val db: Db) {
    private val eligible = C.KIND.`in`(Conversation.Kind.CHANNEL_VALUE.toShort(), Conversation.Kind.GROUP_VALUE.toShort())
        .and(C.DM_KEY.isNull).and(C.ARCHIVED.isFalse).and(C.E2EE.isFalse)
    private val signal = Regex("decision|agreed|deadline|urgent|blocked|incident|action item|결정|확정|마감|긴급|장애|기한|決定|期限|緊急|障害|beschluss|frist|dringend|störung", RegexOption.IGNORE_CASE)
    private val whitespace = Regex("\\s+")
    private fun cutoff(since: Long) = maxOf(since, now() - 86_400_000L)
    private fun excerpt(event: Event): String {
        val text = if (event.plain.hasEdit()) event.plain.edit.content.text else event.plain.message.content.text
        val line = text.trim().replace(whitespace, " ")
        return if (line.length <= 180) line else line.take(179).trimEnd { it.isHighSurrogate() } + "…"
    }

    // A repeated topic, a decision or a message that drew replies is more useful than the last three lines.
    private fun rank(events: List<Event>): Pair<Int, ConversationRecap> {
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
        }.sortedWith(compareByDescending<Pair<Int, Event>> { it.first }.thenByDescending { it.second.seq }).take(3)
        val recap = ConversationRecap.newBuilder()
        for ((_, event) in ranked) recap.addHighlights(RecapHighlight.newBuilder().setSeq(event.seq)
            .setThreadRootSeq(event.plain.message.threadRootSeq).setSourceSeq(edits[event.seq]?.seq ?: event.seq))
        return ranked.sumOf { it.first + 1 } to recap.build()
    }

    suspend fun refresh() {
        val ids = db.tx { dsl ->
            val since = workspaceAgentSince(dsl)
            if (since == 0L) return@tx emptyList()
            dsl.select(C.ID).from(C).leftJoin(R).on(R.CONVERSATION_ID.eq(C.ID))
                .where(eligible, C.LAST_ACTIVITY_AT.ge(cutoff(since)), C.LAST_SEQ.gt(0L),
                    R.THROUGH_SEQ.isNull.or(R.THROUGH_SEQ.lt(C.LAST_SEQ)).or(R.UPDATED_AT.lt(since)))
                .orderBy(R.UPDATED_AT.asc().nullsFirst(), C.LAST_ACTIVITY_AT.desc()).limit(24).fetch(C.ID)
        }
        for (id in ids) db.tx { dsl ->
            val since = workspaceAgentSince(dsl)
            if (since == 0L) return@tx
            val through = dsl.select(C.LAST_SEQ).from(C).where(C.ID.eq(id), eligible).forKeyShare().fetchOne(C.LAST_SEQ) ?: return@tx
            val events = dsl.select(E.PAYLOAD).from(E).join(USERS).on(USERS.ID.eq(E.SENDER_ID))
                .where(E.CONVERSATION_ID.eq(id), E.SEQ.le(through), E.CREATED_AT.ge(cutoff(since)), USERS.IS_BOT.isFalse)
                .orderBy(E.SEQ.desc()).limit(64).fetch(E.PAYLOAD).asReversed().map(Event::parseFrom)
            val (score, refs) = rank(events)
            val at = now()
            dsl.insertInto(R, R.CONVERSATION_ID, R.THROUGH_SEQ, R.UPDATED_AT, R.IMPORTANCE, R.HIGHLIGHTS)
                .values(id, through, at, score, refs.toByteArray()).onConflict(R.CONVERSATION_ID).doUpdate()
                .set(R.THROUGH_SEQ, through).set(R.UPDATED_AT, at).set(R.IMPORTANCE, score).set(R.HIGHLIGHTS, refs.toByteArray())
                .where(R.THROUGH_SEQ.le(through)).execute()
        }
    }

    suspend fun read(p: Principal, workspace: Long): WorkspaceBrief = db.tx { dsl ->
        requireWorkspaceMember(dsl, workspace, p.userId)
        val since = workspaceAgentSince(dsl)
        if (p.user.isBot || since == 0L) throw forbidden("workspace agent unavailable")
        val from = cutoff(since)
        val rows = dsl.select(C.ID, C.NAME, R.HIGHLIGHTS).from(C).join(M).on(M.CONVERSATION_ID.eq(C.ID))
            .join(R).on(R.CONVERSATION_ID.eq(C.ID)).where(eligible, C.WORKSPACE_ID.eq(workspace), M.USER_ID.eq(p.userId),
                R.IMPORTANCE.gt(0), R.UPDATED_AT.ge(from), R.THROUGH_SEQ.eq(C.LAST_SEQ))
            .orderBy(R.IMPORTANCE.desc(), C.LAST_ACTIVITY_AT.desc()).limit(12).fetch { (id, name, bytes) ->
                Triple(id, name, ConversationRecap.parseFrom(bytes).highlightsList)
            }
        if (rows.isEmpty()) return@tx WorkspaceBrief.getDefaultInstance()
        // Hydrate in one query, checking current membership and blocks before fetching any text.
        val events = dsl.select(E.PAYLOAD).from(E).join(M).on(M.CONVERSATION_ID.eq(E.CONVERSATION_ID))
            .where(M.USER_ID.eq(p.userId), E.CREATED_AT.ge(from), DSL.or(rows.map { (id, _, refs) ->
                E.CONVERSATION_ID.eq(id).and(E.SEQ.`in`(refs.flatMap { listOf(it.seq, it.sourceSeq) }))
            })).andNotExists(dsl.selectOne().from(B).where(B.BLOCKER_ID.eq(p.userId), B.BLOCKED_ID.eq(E.SENDER_ID)))
            .fetch(E.PAYLOAD).map(Event::parseFrom).associateBy { it.conversationId to it.seq }
        val brief = WorkspaceBrief.newBuilder()
        for ((id, name, refs) in rows) {
            val recap = ConversationRecap.newBuilder().setConversationId(id).setName(name)
            for (ref in refs) {
                val original = events[id to ref.seq] ?: continue
                val source = events[id to ref.sourceSeq] ?: continue
                if (!original.plain.hasMessage() || (source.seq != ref.seq && source.plain.edit.targetSeq != ref.seq)) continue
                recap.addHighlights(ref.toBuilder().setText(excerpt(source)))
            }
            if (recap.highlightsCount > 0) brief.addRecaps(recap)
        }
        brief.build()
    }
}
