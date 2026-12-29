package me.startupme.orbits

import me.startupme.orbits.db.Tables.USER_BLOCKS
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.proto.v1.*
import org.jooq.Record

class Reports(private val db: Db, private val timeline: Timeline, private val outbox: Outbox, private val settings: Settings, private val auth: Auth) {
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
            val row = dsl.fetchOne("""insert into abuse_reports(reporter_id,subject_id,conversation_id,seq,reason,details,evidence,created_at,workspace_id)
                values (?,?,?,?,?,?,?,?,(select workspace_id from conversations where id=?)) on conflict do nothing returning id,created_at,decision""",
                p.userId, r.userId, r.conversationId, r.seq, r.reason, r.details.trim(), evidence, now(), r.conversationId)
                ?: throw invalid("a report is already pending")
            val receipt = receipt(row)
            val routes = dsl.fetch("""select * from report_notifications where scope_id=0 or scope_id=
                (select workspace_id from abuse_reports where id=?) order by scope_id""", receipt.id)
            val fallback = settings.reportChannel?.takeIf { routes.none { row -> row["scope_id"] == 0L } }
            if (fallback != null) outbox.enqueue(dsl, Outbox.Kind.REPORT, receipt.id, ByteArray(0))
            for (route in routes.distinctBy { it["channel_id"] }) {
                if (route["channel_id"] != 0L && route["channel_id"] != fallback)
                    outbox.enqueue(dsl, Outbox.Kind.REPORT, receipt.id, route["revision"].toString().toByteArray())
            }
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
                .setWorkspaceId(row["workspace_id"] as Long? ?: 0L).setReporterId(row["reporter_id"] as Long).setSubmission(SubmitReport.newBuilder()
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

    private fun destination(dsl: org.jooq.DSLContext, scope: Long, channel: Long, hash: String): Principal {
        val bot = auth.authenticateHash(dsl, hash)?.takeIf { it.user.isBot } ?: throw invalid("invalid bot token")
        if (dsl.fetchOne("""select c.id from conversations c join members m on m.conversation_id=c.id
            join bots b on b.user_id=m.user_id and b.workspace_id=c.workspace_id
            where c.id=? and m.user_id=? and (?=0 or c.workspace_id=?) and c.kind=2 and c.name<>'' and not c.e2ee and not c.archived""",
                channel, bot.userId, scope, scope) == null) throw invalid("add the bot to a private plaintext channel first")
        return bot
    }

    suspend fun notifications(p: Principal, scope: Long, update: ReportNotifications? = null) = db.tx { dsl ->
        if (scope == 0L) requireServerAdmin(dsl, p.userId)
        else requireWorkspaceScope(dsl, scope, p.userId, Scopes.WORKSPACE_ADMIN)
        val channels = dsl.fetch("""select c.id,c.name,c.workspace_id from conversations c join members m on m.conversation_id=c.id
            where m.user_id=? and (?=0 or c.workspace_id=?) and c.kind=2 and c.name<>'' and not c.e2ee and not c.archived order by c.name,c.id""",
            p.userId, scope, scope)
        if (update != null) {
            val channel = update.channelId
            val hash = if (channel == 0L) "" else Tokens.hash(update.botToken)
            if (channel != 0L) {
                if (channels.none { it["id"] == channel }) throw forbidden("not an eligible channel")
                destination(dsl, scope, channel, hash)
            }
            dsl.execute("""insert into report_notifications(scope_id,channel_id,token_hash) values (?,?,?)
                on conflict(scope_id) do update set channel_id=excluded.channel_id,token_hash=excluded.token_hash,revision=default""", scope, channel, hash)
        }
        val current = dsl.fetchOne("select channel_id from report_notifications where scope_id=?", scope)?.get("channel_id") as Long?
        ReportNotifications.newBuilder().setChannelId(current ?: settings.reportChannel?.takeIf { scope == 0L } ?: 0L)
            .addAllChannels(channels.map { ReportNotifications.Channel.newBuilder().setId(it["id"] as Long)
                .setName(it["name"] as String).setWorkspaceId(it["workspace_id"] as Long).build() })
            .addAllReceipts(if (scope == 0L) emptyList() else dsl.fetch("""select id,created_at,decision from abuse_reports
                where workspace_id=? and subject_id<>? order by id desc limit 100""", scope, p.userId).map(::receipt)).build()
    }

    suspend fun notify(id: Long, payload: ByteArray): Outbox.Outcome {
        val (channel, bot, scope) = db.tx { dsl ->
            if (dsl.fetchOne("select id from abuse_reports where id=? and closed_at is null", id) == null) return@tx null
            if (payload.isEmpty()) {
                if (dsl.fetchOne("select 1 from report_notifications where scope_id=0") != null) return@tx null
                val channel = settings.reportChannel ?: return@tx null
                val bot = auth.authenticateHash(dsl, Tokens.hash(settings.reportBotToken!!))?.takeIf { it.user.isBot } ?: return@tx null
                Triple(channel, bot, 0L)
            } else {
                val row = dsl.fetchOne("select * from report_notifications where revision=?", String(payload).toLong()) ?: return@tx null
                val channel = row["channel_id"] as Long
                val scope = row["scope_id"] as Long
                Triple(channel, destination(dsl, scope, channel, row["token_hash"] as String), scope)
            }
        } ?: return Outbox.Outcome.DONE
        val path = if (scope == 0L) "server/reports" else "ws/$scope/settings"
        val text = "Report #$id · ${settings.publicUrl.trimEnd('/')}/admin/#/$path"
        timeline.send(bot, Send.newBuilder().setConversationId(channel).setClientMsgId(if (scope == 0L) -id else Long.MIN_VALUE + id).setPlain(Plain.newBuilder()
            .setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText(text)))).build())
        return Outbox.Outcome.DONE
    }

    suspend fun cleanup() = db.tx { it.execute("delete from abuse_reports where closed_at < ?",
        java.time.Instant.ofEpochMilli(now()).atZone(java.time.ZoneOffset.UTC).minusYears(1).toInstant().toEpochMilli()) }
}
