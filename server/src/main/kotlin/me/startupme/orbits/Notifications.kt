package me.startupme.orbits

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.startupme.orbits.db.Tables.NOTIFICATION_LEVELS
import me.startupme.orbits.db.Tables.NOTIFICATION_SETTINGS
import me.startupme.orbits.db.Tables.PUSH_REGISTRATIONS
import me.startupme.orbits.db.Tables.SESSIONS
import me.startupme.orbits.proto.v1.BadgeCount
import me.startupme.orbits.proto.v1.BadgeMode
import me.startupme.orbits.proto.v1.DoNotDisturb
import me.startupme.orbits.proto.v1.NotificationLevel
import me.startupme.orbits.proto.v1.NotificationSettings
import me.startupme.orbits.proto.v1.PushRegistration
import me.startupme.orbits.proto.v1.UpdateNotificationSettings
import me.startupme.orbits.proto.v1.VapidKey
import org.jooq.DSLContext
import java.time.DateTimeException
import java.time.ZoneId
import java.util.Base64

/** Push registrations and notification settings (docs/notifications.md). Sending comes in the next steps. */
class NotificationService(
    private val db: Db, private val webhooks: Webhooks, private val allowPrivate: Boolean, private val vapid: Vapid, private val gateways: Set<String>,
) {
    fun vapidKey(): VapidKey = VapidKey.newBuilder().setPublicKey(Base64.getUrlEncoder().withoutPadding().encodeToString(vapid.publicKey)).build()


    /** Registers (or replaces) the calling device's push target. */
    suspend fun register(p: Principal, r: PushRegistration) {
        val address = r.address.trim()
        when (r.channel) {
            PushRegistration.Channel.WEB_PUSH, PushRegistration.Channel.UNIFIED_PUSH -> {
                if (r.appId.isNotEmpty() || r.gatewayUrl.isNotEmpty()) throw invalid("app_id and gateway_url are only for APNS and FCM")
                if (r.channel == PushRegistration.Channel.WEB_PUSH && !address.startsWith("https://") && !allowPrivate) throw invalid("a Web Push endpoint is an https URL")
                // The server will POST to this URL, so it gets the same SSRF guard as webhooks.
                withContext(Dispatchers.IO) { webhooks.validate(address) }
            }
            PushRegistration.Channel.APNS, PushRegistration.Channel.FCM -> {
                if (address.isEmpty() || address.length > 4096 || address.any { it.isWhitespace() }) throw invalid("address must be the device token")
                if (r.appId.isBlank() || r.appId.length > 255) throw invalid("app_id is required for APNS and FCM")
                // The server's gateway key goes to that URL, so only gateways the admin configured are allowed.
                if (r.gatewayUrl.isNotEmpty() && r.gatewayUrl.trimEnd('/') !in gateways) throw invalid("gateway_url is not a push gateway this server uses")
            }
            else -> throw invalid("channel is required")
        }
        val keys = !r.p256Dh.isEmpty || !r.auth.isEmpty
        if (keys && (r.auth.size() != 16 || runCatching { P256.publicKey(r.p256Dh.toByteArray()) }.isFailure)) {
            throw invalid("p256dh must be an uncompressed P-256 point on the curve (65 bytes) and auth 16 bytes, or both empty")
        }
        db.tx { dsl ->
            dsl.insertInto(PUSH_REGISTRATIONS)
                .set(PUSH_REGISTRATIONS.DEVICE_ID, p.deviceId)
                .set(PUSH_REGISTRATIONS.USER_ID, p.userId)
                .set(PUSH_REGISTRATIONS.CHANNEL, r.channelValue.toShort())
                .set(PUSH_REGISTRATIONS.ADDRESS, address)
                .set(PUSH_REGISTRATIONS.APP_ID, r.appId)
                .set(PUSH_REGISTRATIONS.GATEWAY_URL, r.gatewayUrl.trimEnd('/'))
                .set(PUSH_REGISTRATIONS.P256DH, if (keys) r.p256Dh.toByteArray() else null)
                .set(PUSH_REGISTRATIONS.AUTH, if (keys) r.auth.toByteArray() else null)
                .set(PUSH_REGISTRATIONS.CREATED_AT, now())
                .onConflict(PUSH_REGISTRATIONS.DEVICE_ID).doUpdate()
                .set(PUSH_REGISTRATIONS.CHANNEL, r.channelValue.toShort())
                .set(PUSH_REGISTRATIONS.ADDRESS, address)
                .set(PUSH_REGISTRATIONS.APP_ID, r.appId)
                .set(PUSH_REGISTRATIONS.GATEWAY_URL, r.gatewayUrl.trimEnd('/'))
                .set(PUSH_REGISTRATIONS.P256DH, if (keys) r.p256Dh.toByteArray() else null)
                .set(PUSH_REGISTRATIONS.AUTH, if (keys) r.auth.toByteArray() else null)
                .set(PUSH_REGISTRATIONS.CREATED_AT, now())
                .execute()
        }
    }

    suspend fun unregister(p: Principal) {
        db.tx { dsl -> dsl.deleteFrom(PUSH_REGISTRATIONS).where(PUSH_REGISTRATIONS.DEVICE_ID.eq(p.deviceId)).execute() }
    }

    suspend fun settings(p: Principal): NotificationSettings = db.tx { dsl -> load(dsl, p.userId) }

    suspend fun badge(p: Principal): BadgeCount = db.tx { dsl ->
        BadgeCount.newBuilder().setCount(badgeOf(dsl, p.userId)).build()
    }

    suspend fun update(p: Principal, r: UpdateNotificationSettings): NotificationSettings {
        if (r.workspaceDefaultsCount + r.conversationsCount > 500) throw invalid("at most 500 level changes per call")
        if (r.hasPausedUntil() && r.pausedUntil < 0) throw invalid("paused_until must be 0 or a time")
        if (r.hasDnd()) validate(r.dnd)
        return db.tx { dsl ->
            val row = dsl.selectFrom(NOTIFICATION_SETTINGS).where(NOTIFICATION_SETTINGS.USER_ID.eq(p.userId)).fetchOne()
                ?: dsl.newRecord(NOTIFICATION_SETTINGS).apply { userId = p.userId }
            if (r.hasBadge()) row.badge = r.badgeValue.toShort()
            if (r.hasHidePreviews()) row.hidePreviews = r.hidePreviews
            if (r.hasPausedUntil()) row.pausedUntil = r.pausedUntil
            if (r.hasDnd()) {
                row.dndEnabled = r.dnd.enabled
                row.dndStart = r.dnd.startMinute
                row.dndEnd = r.dnd.endMinute
                row.dndTimeZone = r.dnd.timeZone.ifEmpty { "UTC" }
            }
            if (r.hasReactions()) row.reactions = r.reactions
            if (r.hasEmailDigest()) row.emailDigest = r.emailDigest
            row.updatedAt = now()
            row.store()
            for ((workspaceId, level) in r.workspaceDefaultsValueMap) {
                requireWorkspaceMember(dsl, workspaceId, p.userId)
                setLevel(dsl, p.userId, WORKSPACE, workspaceId, level)
            }
            for ((conversationId, level) in r.conversationsValueMap) {
                if (level == NotificationLevel.DMS_ONLY_VALUE) throw invalid("DMS_ONLY is a workspace default, not a conversation level")
                requireMember(dsl, conversationId, p.userId)
                setLevel(dsl, p.userId, CONVERSATION, conversationId, level)
            }
            load(dsl, p.userId)
        }
    }

    /** Periodic: registrations of devices that are signed out everywhere. */
    suspend fun cleanup() = db.tx { dsl ->
        dsl.deleteFrom(PUSH_REGISTRATIONS).where(PUSH_REGISTRATIONS.DEVICE_ID.notIn(dsl.select(SESSIONS.DEVICE_ID).from(SESSIONS))).execute()
    }

    private fun validate(d: DoNotDisturb) {
        if (d.startMinute >= MINUTES_PER_DAY || d.endMinute >= MINUTES_PER_DAY) throw invalid("dnd minutes must be below 1440")
        if (d.timeZone.isNotEmpty()) {
            try { ZoneId.of(d.timeZone) } catch (e: DateTimeException) { throw invalid("unknown time_zone") }
        }
    }

    private fun setLevel(dsl: DSLContext, userId: Long, scope: Short, scopeId: Long, level: Int) {
        if (level == NotificationLevel.LEVEL_UNSPECIFIED_VALUE) {
            dsl.deleteFrom(NOTIFICATION_LEVELS).where(NOTIFICATION_LEVELS.USER_ID.eq(userId), NOTIFICATION_LEVELS.SCOPE.eq(scope), NOTIFICATION_LEVELS.SCOPE_ID.eq(scopeId)).execute()
            return
        }
        if (NotificationLevel.forNumber(level) == null) throw invalid("unknown level")
        dsl.insertInto(NOTIFICATION_LEVELS)
            .set(NOTIFICATION_LEVELS.USER_ID, userId).set(NOTIFICATION_LEVELS.SCOPE, scope)
            .set(NOTIFICATION_LEVELS.SCOPE_ID, scopeId).set(NOTIFICATION_LEVELS.LEVEL, level.toShort())
            .onConflict(NOTIFICATION_LEVELS.USER_ID, NOTIFICATION_LEVELS.SCOPE, NOTIFICATION_LEVELS.SCOPE_ID).doUpdate()
            .set(NOTIFICATION_LEVELS.LEVEL, level.toShort())
            .execute()
    }

    private fun load(dsl: DSLContext, userId: Long): NotificationSettings {
        val row = dsl.selectFrom(NOTIFICATION_SETTINGS).where(NOTIFICATION_SETTINGS.USER_ID.eq(userId)).fetchOne()
        val levels = dsl.selectFrom(NOTIFICATION_LEVELS).where(NOTIFICATION_LEVELS.USER_ID.eq(userId)).fetch()
        return NotificationSettings.newBuilder()
            .setBadgeValue(row?.badge?.toInt() ?: BadgeMode.DMS_AND_MENTIONS_VALUE)
            .setHidePreviews(row?.hidePreviews ?: false)
            .setPausedUntil(row?.pausedUntil ?: 0)
            .setDnd(DoNotDisturb.newBuilder()
                .setEnabled(row?.dndEnabled ?: false).setStartMinute(row?.dndStart ?: 0).setEndMinute(row?.dndEnd ?: 0)
                .setTimeZone(row?.dndTimeZone ?: "UTC"))
            .setReactions(row?.reactions ?: false)
            .setEmailDigest(row?.emailDigest ?: false)
            .putAllWorkspaceDefaultsValue(levels.filter { it.scope == WORKSPACE }.associate { it.scopeId to it.level.toInt() })
            .putAllConversationsValue(levels.filter { it.scope == CONVERSATION }.associate { it.scopeId to it.level.toInt() })
            .build()
    }

    private companion object {
        const val WORKSPACE: Short = 1
        const val CONVERSATION: Short = 2
        const val MINUTES_PER_DAY = 24 * 60
    }
}

