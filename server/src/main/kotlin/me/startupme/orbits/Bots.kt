package me.startupme.orbits

import io.ktor.websocket.CloseReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.startupme.orbits.db.Tables.BOTS
import me.startupme.orbits.db.Tables.CONVERSATIONS
import me.startupme.orbits.db.Tables.INSTALLATIONS
import me.startupme.orbits.db.Tables.MEMBERS
import me.startupme.orbits.db.Tables.SESSIONS
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.Tables.WORKSPACE_GRANTS
import me.startupme.orbits.db.Tables.WORKSPACE_MEMBERS
import me.startupme.orbits.db.tables.records.BotsRecord
import me.startupme.orbits.db.tables.records.UsersRecord
import me.startupme.orbits.proto.v1.Bot
import me.startupme.orbits.proto.v1.BotCreated
import me.startupme.orbits.proto.v1.Bots
import me.startupme.orbits.proto.v1.CreateBot
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException

/** Bot accounts (D8): users with is_bot, owned by one workspace, managed by its admins. */
class BotService(private val db: Db, private val hub: Hub, private val webhooks: Webhooks) {

    suspend fun create(p: Principal, workspaceId: Long, r: CreateBot): BotCreated {
        val handle = r.handle.lowercase()
        if (!HANDLE.matches(handle)) throw invalid("handle must match ${HANDLE.pattern}")
        if (r.displayName.length > 64) throw invalid("display_name is too long")
        val scopes = r.scopesList.toSet().ifEmpty { Scopes.MEMBER_PRESET }
        if (!Scopes.WORKSPACE.containsAll(scopes)) throw invalid("unknown workspace scope")
        val url = r.webhookUrl.trim().ifEmpty { null }
        if (url != null) withContext(Dispatchers.IO) { webhooks.validate(url) }
        val secret = url?.let { Tokens.new() }
        try {
            val created = db.tx { dsl ->
                // Only workspace admins create bots, and they hold every workspace scope, so a bot never exceeds its creator (D10).
                requireWorkspaceScope(dsl, workspaceId, p.userId, Scopes.WORKSPACE_ADMIN)
                val (user, bot, token) = createBotUser(dsl, workspaceId, handle, r.displayName.ifBlank { handle }, scopes, p.userId, url, secret)
                BotCreated.newBuilder().setBot(toProto(user, bot, scopes)).setToken(token).setWebhookSecret(secret ?: "").build()
            }
            webhooks.set(created.bot.user.id, url, secret)
            announceJoined(db, hub, workspaceId, created.bot.user.id)
            return created
        } catch (e: DataAccessException) {
            if (e.isUniqueViolation()) throw invalid("handle is taken")
            throw e
        }
    }

    suspend fun list(p: Principal, workspaceId: Long, afterId: Long = 0, limit: Int = 0): Bots = db.tx { dsl ->
        requireWorkspaceReader(dsl, workspaceId, p.userId)
        val n = if (limit <= 0) 200 else minOf(limit, 500)
        val page = dsl.select(USERS.asterisk(), BOTS.asterisk(), INSTALLATIONS.APP_ID).from(BOTS).join(USERS).on(USERS.ID.eq(BOTS.USER_ID))
            .leftJoin(INSTALLATIONS).on(INSTALLATIONS.BOT_USER_ID.eq(BOTS.USER_ID))
            .where(BOTS.WORKSPACE_ID.eq(workspaceId), BOTS.USER_ID.gt(afterId)).orderBy(USERS.ID).limit(n + 1).fetch()
        val rows = page.take(n)
        val grants = dsl.select(WORKSPACE_GRANTS.USER_ID, WORKSPACE_GRANTS.SCOPE).from(WORKSPACE_GRANTS)
            .where(WORKSPACE_GRANTS.WORKSPACE_ID.eq(workspaceId)).fetchGroups(WORKSPACE_GRANTS.USER_ID, WORKSPACE_GRANTS.SCOPE)
        Bots.newBuilder().addAllBots(rows.map {
            val user = it.into(USERS)
            toProto(user, it.into(BOTS), grants[user.id].orEmpty(), it[INSTALLATIONS.APP_ID])
        }).setNextAfterId(if (page.size > n) rows.last()[USERS.ID] else 0).build()
    }

    /** Replaces the bot's token (and webhook secret); the old token stops working at once. */
    suspend fun rotate(p: Principal, workspaceId: Long, botId: Long): BotCreated {
        val created = db.tx { dsl ->
            val bot = requireBot(dsl, p, workspaceId, botId)
            if (dsl.fetchExists(INSTALLATIONS, INSTALLATIONS.BOT_USER_ID.eq(botId))) throw invalid("this bot is an app installation; reinstall the app instead")
            dsl.deleteFrom(SESSIONS).where(SESSIONS.USER_ID.eq(botId)).execute()
            val secret = bot.webhookUrl?.let { Tokens.new() }
            dsl.update(BOTS).set(BOTS.WEBHOOK_SECRET, secret).where(BOTS.USER_ID.eq(botId)).execute()
            bot.webhookSecret = secret
            val (_, token) = issueSession(dsl, botId, "bot")
            val user = dsl.selectFrom(USERS).where(USERS.ID.eq(botId)).fetchOne()!!
            val scopes = workspaceScopes(dsl, workspaceId, botId).orEmpty()
            BotCreated.newBuilder().setBot(toProto(user, bot, scopes)).setToken(token).setWebhookSecret(secret ?: "").build()
        }
        webhooks.set(botId, created.bot.webhookUrl.ifEmpty { null }, created.webhookSecret.ifEmpty { null })
        hub.kick(botId, REVOKED) { true }
        return created
    }

    /** Removes the bot from its workspace and conversations and revokes its token. Its past messages stay. */
    suspend fun delete(p: Principal, workspaceId: Long, botId: Long) {
        val audience = db.tx { dsl ->
            requireBot(dsl, p, workspaceId, botId)
            workspaceAudience(dsl, workspaceId).also { removeBot(dsl, workspaceId, botId) }
        }
        afterRemoval(botId)
        announceLeft(hub, audience, workspaceId, botId)
    }

    suspend fun webhookDeliveries(p: Principal, workspaceId: Long, botId: Long, beforeId: Long, limit: Int) =
        webhooks.deliveries(listOf(db.tx { dsl -> requireBot(dsl, p, workspaceId, botId).userId }), beforeId, limit)

    /** Disconnects a removed bot and stops its webhook. Call after the removing transaction commits. */
    fun afterRemoval(botId: Long) {
        webhooks.set(botId, null, null)
        hub.kick(botId, REVOKED) { true }
    }

    private fun requireBot(dsl: DSLContext, p: Principal, workspaceId: Long, botId: Long): BotsRecord {
        requireWorkspaceScope(dsl, workspaceId, p.userId, Scopes.WORKSPACE_ADMIN)
        return dsl.selectFrom(BOTS).where(BOTS.USER_ID.eq(botId), BOTS.WORKSPACE_ID.eq(workspaceId)).fetchOne()
            ?: throw notFound("bot not found")
    }

    private fun toProto(user: UsersRecord, bot: BotsRecord, scopes: Collection<String>, appId: Long? = null): Bot = Bot.newBuilder()
        .setUser(user.toProto())
        .addAllScopes(scopes.sorted())
        .setWebhookUrl(bot.webhookUrl ?: "")
        .setCreatedBy(bot.createdBy)
        .setCreatedAt(bot.createdAt)
        .setAppId(appId ?: 0)
        .build()

    private companion object {
        val REVOKED = CloseReason(CloseReason.Codes.VIOLATED_POLICY, "bot token revoked")
    }
}

/** A bot user in one workspace with a never-idling session; returns (user, bot row, token). */
fun createBotUser(
    dsl: DSLContext, workspaceId: Long, handle: String, displayName: String, scopes: Set<String>,
    createdBy: Long, webhookUrl: String?, webhookSecret: String?,
): Triple<UsersRecord, BotsRecord, String> {
    val user = dsl.insertInto(USERS)
        .set(USERS.HANDLE, handle)
        .set(USERS.DISPLAY_NAME, displayName)
        .set(USERS.IS_BOT, true)
        .set(USERS.CREATED_AT, now())
        .returning().fetchOne()!!
    joinWorkspace(dsl, workspaceId, user.id, scopes)
    val bot = dsl.insertInto(BOTS)
        .set(BOTS.USER_ID, user.id)
        .set(BOTS.WORKSPACE_ID, workspaceId)
        .set(BOTS.CREATED_BY, createdBy)
        .set(BOTS.WEBHOOK_URL, webhookUrl)
        .set(BOTS.WEBHOOK_SECRET, webhookSecret)
        .set(BOTS.CREATED_AT, now())
        .returning().fetchOne()!!
    val (_, token) = issueSession(dsl, user.id, "bot")
    return Triple(user, bot, token)
}

/** Removes a bot from its workspace and conversations and revokes its sessions. Its past messages stay. */
fun removeBot(dsl: DSLContext, workspaceId: Long, botId: Long) {
    dsl.deleteFrom(SESSIONS).where(SESSIONS.USER_ID.eq(botId)).execute()
    dsl.deleteFrom(MEMBERS).where(
        MEMBERS.USER_ID.eq(botId),
        MEMBERS.CONVERSATION_ID.`in`(dsl.select(CONVERSATIONS.ID).from(CONVERSATIONS).where(CONVERSATIONS.WORKSPACE_ID.eq(workspaceId))),
    ).execute()
    dsl.deleteFrom(WORKSPACE_MEMBERS).where(WORKSPACE_MEMBERS.WORKSPACE_ID.eq(workspaceId), WORKSPACE_MEMBERS.USER_ID.eq(botId)).execute()
    dsl.deleteFrom(INSTALLATIONS).where(INSTALLATIONS.BOT_USER_ID.eq(botId)).execute()
    dsl.deleteFrom(BOTS).where(BOTS.USER_ID.eq(botId)).execute()
}
