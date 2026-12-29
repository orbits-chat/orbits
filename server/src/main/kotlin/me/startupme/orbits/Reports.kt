package me.startupme.orbits

import me.startupme.orbits.db.Tables.USER_BLOCKS
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.proto.v1.*
import org.jooq.Record

class Reports(private val db: Db, private val timeline: Timeline, private val outbox: Outbox, private val settings: Settings) {
    private val limit = TokenBucket(1.0 / 60, 5.0)

    suspend fun submit(p: Principal, r: SubmitReport): ReportReceipt {
        if (p.user.isBot) throw forbidden("human account required")
        if (r.userId <= 0 || r.userId == p.userId || r.reason !in setOf("spam", "harassment", "fraud", "content", "privacy", "other") ||
            r.details.length > 1000 || '\u0000' in r.details || r.conversationId < 0 || r.seq < 0 ||
            (r.seq == 0L) != (r.conversationId == 0L) || (r.seq == 0L && r.includeText)) throw invalid("invalid report")
        if (!limit.take(p.userId)) throw rateLimited()
        return db.tx { dsl ->
            if (sharedWorkspaceUsers(dsl, p.userId, setOf(r.userId)).isEmpty() ||
                !dsl.fetchExists(USERS, USERS.ID.eq(r.userId), USERS.DELETED_AT.isNull)) throw notFound("user not found")
            val evidence = if (r.seq > 0) timeline.reportEvidence(dsl, p.userId, r) else null
            if (r.block) {
                if (!isPublicServer(dsl)) throw forbidden("blocking is disabled")
                dsl.insertInto(USER_BLOCKS, USER_BLOCKS.BLOCKER_ID, USER_BLOCKS.BLOCKED_ID)
                    .values(p.userId, r.userId).onConflictDoNothing().execute()
            }
            val row = dsl.fetchOne("""insert into abuse_reports(reporter_id,subject_id,conversation_id,seq,reason,details,evidence,created_at)
                values (?,?,?,?,?,?,?,?) on conflict do nothing returning id,created_at,decision""",
                p.userId, r.userId, r.conversationId, r.seq, r.reason, r.details.trim(), evidence, now())
                ?: throw invalid("a report is already pending")
            val receipt = receipt(row)
            if (settings.reportChannel != null) outbox.enqueue(dsl, Outbox.Kind.REPORT, receipt.id, ByteArray(0))
            receipt
        }
    }

    private fun receipt(row: Record) = ReportReceipt.newBuilder().setId(row["id"] as Long).setCreatedAt(row["created_at"] as Long)
        .setStatus(when (val status = row["decision"] as String) { "warned" -> "resolved"; else -> status }).build()

    suspend fun history(p: Principal): ReportHistory = db.tx { dsl ->
        ReportHistory.newBuilder().addAllReports(dsl.fetch("""select id, created_at, decision from abuse_reports where reporter_id=?
            union all select 0,closed_at,'warning' from abuse_reports where subject_id=? and decision='warned'
            order by created_at desc limit 100""", p.userId, p.userId).map(::receipt)).build()
    }

    suspend fun list(p: Principal, after: Long, closed: Boolean): AbuseReports = db.tx { dsl ->
        requireServerAdmin(dsl, p.userId)
        val rows = dsl.fetch("""select * from abuse_reports where id > ? and (closed_at is not null)=?
            and subject_id<>? order by id limit 26""", after, closed, p.userId)
        AbuseReports.newBuilder().apply {
            for (row in rows.take(25)) addReports(AbuseReport.newBuilder().setReceipt(receipt(row))
                .setReporterId(row["reporter_id"] as Long).setSubmission(SubmitReport.newBuilder()
                    .setUserId(row["subject_id"] as Long).setConversationId(row["conversation_id"] as Long)
                    .setSeq(row["seq"] as Long).setReason(row["reason"] as String).setDetails(row["details"] as String)
                    .setIncludeText(row["evidence"] != null))
                .setEvidence(row["evidence"] as String? ?: "").setDecision(row["decision"] as String)
                .setNote(row["note"] as String).setReviewerId(row["reviewer_id"] as Long? ?: 0L))
            if (rows.size > 25) nextAfterId = rows[24]["id"] as Long
        }.build()
    }

    suspend fun review(p: Principal, id: Long, r: ReviewReport) = db.tx { dsl ->
        requireServerAdmin(dsl, p.userId)
        if (r.decision !in setOf("reviewing", "dismissed", "warned", "resolved") || r.note.length > 1000 ||
            '\u0000' in r.note || (r.decision != "reviewing" && r.note.isBlank())) throw invalid("decision and internal reason required")
        val closed = if (r.decision == "reviewing") null else now()
        if (dsl.execute("""update abuse_reports set decision=?,note=?,reviewer_id=?,closed_at=?
            where id=? and closed_at is null and subject_id<>?""", r.decision, r.note.trim(), p.userId, closed, id, p.userId) != 1)
            throw forbidden("cannot review this report")
        Ok.getDefaultInstance()
    }

    suspend fun notify(auth: Auth, id: Long): Outbox.Outcome {
        val channel = settings.reportChannel ?: return Outbox.Outcome.DROP
        val bot = auth.authenticate(settings.reportBotToken!!)?.takeIf { it.user.isBot } ?: return Outbox.Outcome.DROP
        if (db.tx { it.fetchOne("select id from abuse_reports where id=? and closed_at is null", id) } == null)
            return Outbox.Outcome.DONE
        val text = "Report #$id · ${settings.publicUrl.trimEnd('/')}/admin/#/server/reports"
        timeline.send(bot, Send.newBuilder().setConversationId(channel).setClientMsgId(-id).setPlain(Plain.newBuilder()
            .setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText(text)))).build())
        return Outbox.Outcome.DONE
    }

    suspend fun cleanup() = db.tx { it.execute("delete from abuse_reports where closed_at < ?",
        java.time.Instant.ofEpochMilli(now()).atZone(java.time.ZoneOffset.UTC).minusYears(1).toInstant().toEpochMilli()) }
}
