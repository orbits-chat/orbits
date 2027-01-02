package me.startupme.orbits

import io.ktor.websocket.CloseReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.startupme.orbits.db.Tables.DEVICES
import me.startupme.orbits.db.Tables.INVITES
import me.startupme.orbits.db.Tables.PUSH_REGISTRATIONS
import me.startupme.orbits.db.Tables.SERVER_GRANTS
import me.startupme.orbits.db.Tables.SESSIONS
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.tables.records.UsersRecord
import me.startupme.orbits.proto.v1.AuthResult
import me.startupme.orbits.proto.v1.ChangePassword
import me.startupme.orbits.proto.v1.Device
import me.startupme.orbits.proto.v1.Devices
import me.startupme.orbits.proto.v1.LoginRequest
import me.startupme.orbits.proto.v1.Me
import me.startupme.orbits.proto.v1.PushRegistration
import me.startupme.orbits.proto.v1.SetPassword
import me.startupme.orbits.proto.v1.SetScopes
import me.startupme.orbits.proto.v1.SignupRequest
import me.startupme.orbits.proto.v1.User
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.jooq.exception.DataAccessException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

data class Principal(val user: User, val deviceId: Long, val agentWorkspace: Long = 0, val agentRevision: Long = 0) {
    val userId: Long get() = user.id
}

class Auth(private val db: Db, private val settings: Settings, private val hub: Hub, private val notifier: Notifier, private val mail: AccountMail, private val workspaces: WorkspaceService) {
    private val idleMillis = settings.sessionIdleDays * DAY
    val limits = Limits()
    private val signupsPerIp = RateLimiter(max = 10, windowMillis = HOUR)
    private val loginsPerIp = RateLimiter(max = 30, windowMillis = 5 * MINUTE)
    private val loginFailuresPerHandle = RateLimiter(max = 10, windowMillis = 15 * MINUTE)

    suspend fun signup(r: SignupRequest, ip: String): AuthResult {
        if (!signupsPerIp.hit(ip)) throw rateLimited()
        val agreement = r.acceptedAgreement.takeIf { settings.officialServer }
        if (agreement != null && agreement != "terms:v1,acceptable-use:v1")
            throw invalid("accept the current terms and content policy on the official signup page")
        val requestedHandle = r.handle.lowercase()
        val email = r.email.trim().lowercase()
        if (requestedHandle.isNotEmpty() && !HANDLE.matches(requestedHandle)) throw invalid("handle must match ${HANDLE.pattern}")
        if (email.length > 254 || !EMAIL.matches(email)) throw invalid("email is invalid")
        validatePassword(r.password)
        if (r.displayName.length > 64) throw invalid("display_name is too long")
        val hash = withContext(Dispatchers.Default) { Passwords.hash(r.password) }
        var joined: Long? = null
        try {
            return db.tx { dsl ->
                val publicServer = isPublicServer(dsl)
                val displayName = if (publicServer) r.displayName.trim() else r.displayName
                if (publicServer && displayName.isEmpty()) throw invalid("display_name is required")
                if (!publicServer && requestedHandle.isEmpty()) throw invalid("handle is required")
                db.words.check(dsl, 0, displayName, requestedHandle, locale = I18n.localeOf(r.locale))
                val first = dsl.fetchCount(USERS) == 0
                val workspaceId = r.inviteCode.takeIf { it.isNotEmpty() }?.let { consumeInvite(dsl, it) }
                if (!first && !settings.openSignup && workspaceId == null) throw forbidden("signup requires an invite")
                fun insertUser(handle: String) = dsl.insertInto(USERS)
                    .set(USERS.HANDLE, handle)
                    .set(USERS.EMAIL, email)
                    .set(USERS.DISPLAY_NAME, displayName.ifBlank { handle })
                    .set(USERS.PASSWORD_HASH, hash)
                    .set(USERS.LOCALE, I18n.supported(r.locale))
                    .set(USERS.CREATED_AT, now())
                    .set(USERS.SIGNUP_AGREEMENT, agreement)
                    .onConflict(USERS.HANDLE).doNothing()
                    .returning().fetchOne()
                val user = if (requestedHandle.isNotEmpty()) {
                    insertUser(requestedHandle) ?: throw invalid("handle or email is taken")
                } else {
                    (1..8).firstNotNullOfOrNull { insertUser(randomHandle()) } ?: throw rateLimited()
                }
                // The first account administers the server, so a fresh install can bootstrap itself (D10).
                if (first) grantServerScopes(dsl, user.id, Scopes.SERVER)
                mail.sendVerification(dsl, user.id, email)
                val result = issue(dsl, user, r.deviceName)
                if (workspaceId != null) workspaces.joinMember(dsl, workspaceId, Principal(result.user, result.deviceId))
                joined = workspaceId
                result
            }.also { result -> joined?.let { announceJoined(db, hub, it, result.user.id) } }
        } catch (e: DataAccessException) {
            if (e.isUniqueViolation()) throw invalid("handle or email is taken")
            throw e
        }
    }

    suspend fun login(r: LoginRequest, ip: String): AuthResult {
        val identifier = r.handle.trim().lowercase()
        if (!loginsPerIp.hit(ip)) throw rateLimited()
        val user = db.tx { dsl ->
            val field = if ('@' in identifier && isPublicServer(dsl)) USERS.EMAIL else USERS.HANDLE
            dsl.selectFrom(USERS).where(field.eq(identifier)).fetchOne()
        }
        val handle = user?.handle ?: identifier
        // Attempts over the per-address limit above are not recorded, so a flood cannot fill the table.
        if (loginFailuresPerHandle.blocked(handle)) {
            db.logAttempt("login", "limited", user?.id, ip)
            throw rateLimited()
        }
        // Verify against a dummy hash for unknown users so timing does not reveal which handles exist.
        val ok = withContext(Dispatchers.Default) { Passwords.verify(r.password, user?.passwordHash ?: DUMMY_HASH) }
        if (user == null || !ok) {
            loginFailuresPerHandle.hit(handle)
            db.logAttempt("login", "rejected", user?.id, ip)
            throw unauthenticated("invalid credentials")
        }
        if (user.suspendedAt != null) {
            db.logAttempt("login", "suspended", user.id, ip)
            throw forbidden("this account is suspended")
        }
        val device = r.deviceName.trim().take(64)
        val result = db.tx { dsl -> issue(dsl, user, r.deviceName).also { notifier.queueNewDevice(dsl, user.id, it.deviceId, device) } }
        db.logAttempt("login", "ok", user.id, ip)
        mail.securityNotice(user.id, MailTemplates.Kind.NEW_SIGN_IN) { locale ->
            mapOf("handle" to user.handle, "device" to device.ifEmpty { I18n.t(locale, "a new device") },
                "time" to java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").format(java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)))
        }
        return result
    }

    suspend fun authenticate(token: String): Principal? = db.tx { authenticateHash(it, Tokens.hash(token), touch = true) }

    internal fun authenticateHash(dsl: DSLContext, tokenHash: String, touch: Boolean = false): Principal? {
        val now = now()
        val row = dsl.select(USERS.asterisk(), SESSIONS.DEVICE_ID, SESSIONS.LAST_USED_AT)
            .from(SESSIONS).join(USERS).on(USERS.ID.eq(SESSIONS.USER_ID))
            .where(SESSIONS.TOKEN_HASH.eq(tokenHash), SESSIONS.LAST_USED_AT.gt(now - idleMillis).or(USERS.IS_BOT.isTrue),
                USERS.SUSPENDED_AT.isNull, USERS.DELETED_AT.isNull, USERS.IS_BOT.isFalse.or(DSL.notExists(suspendedAppBot(USERS.ID))))
            .fetchOne() ?: return null
        // Hourly granularity keeps authentication from writing on every request.
        if (touch && row[SESSIONS.LAST_USED_AT] < now - HOUR) {
            dsl.update(SESSIONS).set(SESSIONS.LAST_USED_AT, now).where(SESSIONS.TOKEN_HASH.eq(tokenHash)).execute()
        }
        return Principal(row.into(USERS).toProto(), row[SESSIONS.DEVICE_ID])
    }

    suspend fun me(p: Principal): Me = db.tx { dsl ->
        val user = dsl.selectFrom(USERS).where(USERS.ID.eq(p.userId)).fetchOne()!!
        Me.newBuilder()
            .setUser(user.toProto())
            .setEmail(user.email ?: "")
            .setEmailVerified(user.emailVerified)
            .addAllScopes(serverScopes(dsl, p.userId).sorted())
            .setLocale(I18n.localeOf(user.locale))
            .setOpenWorkspaceCreation(settings.openWorkspaceCreation)
            .setPublicServer(isPublicServer(dsl))
            .setFeedbackEnabled(settings.feedbackUrl != null)
            .build()
    }

    suspend fun devices(p: Principal): Devices = db.tx { dsl ->
        val rows = dsl.select(DEVICES.ID, DEVICES.NAME, DEVICES.CREATED_AT, SESSIONS.LAST_USED_AT, PUSH_REGISTRATIONS.CHANNEL)
            .from(DEVICES).join(SESSIONS).on(SESSIONS.DEVICE_ID.eq(DEVICES.ID))
            .leftJoin(PUSH_REGISTRATIONS).on(PUSH_REGISTRATIONS.DEVICE_ID.eq(DEVICES.ID))
            .where(DEVICES.USER_ID.eq(p.userId), SESSIONS.LAST_USED_AT.gt(now() - idleMillis))
            .orderBy(DEVICES.ID)
            .fetch()
        Devices.newBuilder().addAllDevices(rows.map {
            Device.newBuilder()
                .setId(it[DEVICES.ID])
                .setName(it[DEVICES.NAME])
                .setCreatedAt(it[DEVICES.CREATED_AT])
                .setLastUsedAt(it[SESSIONS.LAST_USED_AT])
                .setCurrent(it[DEVICES.ID] == p.deviceId)
                .setPushChannel(it[PUSH_REGISTRATIONS.CHANNEL]?.let { c -> PushRegistration.Channel.forNumber(c.toInt())?.name } ?: "")
                .build()
        }).build()
    }

    /** Signs a device out everywhere, including its open WebSockets. Logout is revoking your own device. */
    suspend fun revokeDevice(p: Principal, deviceId: Long) {
        val ended = db.tx { dsl ->
            if (!dsl.fetchExists(SESSIONS, SESSIONS.DEVICE_ID.eq(deviceId), SESSIONS.USER_ID.eq(p.userId))) throw notFound("device not found")
            dsl.deleteFrom(PUSH_REGISTRATIONS).where(PUSH_REGISTRATIONS.DEVICE_ID.eq(deviceId), PUSH_REGISTRATIONS.USER_ID.eq(p.userId)).execute()
            endSessions(dsl, SESSIONS.DEVICE_ID.eq(deviceId).and(SESSIONS.USER_ID.eq(p.userId)))
        }
        hub.kick(p.userId, REVOKED) { it.deviceId == deviceId }
        ended.publish(hub)
    }

    /** Changing your own password needs the current one; your other devices are signed out. */
    suspend fun changePassword(p: Principal, r: ChangePassword, ip: String) {
        if (loginFailuresPerHandle.blocked(p.user.handle)) throw rateLimited()
        val stored = db.tx { it.select(USERS.PASSWORD_HASH).from(USERS).where(USERS.ID.eq(p.userId)).fetchOne(USERS.PASSWORD_HASH) }
            ?: throw invalid("this account has no password")
        if (!withContext(Dispatchers.Default) { Passwords.verify(r.currentPassword, stored) }) {
            loginFailuresPerHandle.hit(p.user.handle)
            db.logAttempt("password_change", "rejected", p.userId, ip)
            throw ApiError(me.startupme.orbits.proto.v1.Error.Code.FORBIDDEN, "current password is wrong")
        }
        validatePassword(r.newPassword)
        val hash = withContext(Dispatchers.Default) { Passwords.hash(r.newPassword) }
        val ended = db.tx { dsl ->
            dsl.update(USERS).set(USERS.PASSWORD_HASH, hash).where(USERS.ID.eq(p.userId)).execute()
            dsl.deleteFrom(PUSH_REGISTRATIONS).where(PUSH_REGISTRATIONS.USER_ID.eq(p.userId), PUSH_REGISTRATIONS.DEVICE_ID.ne(p.deviceId)).execute()
            endSessions(dsl, SESSIONS.USER_ID.eq(p.userId).and(SESSIONS.DEVICE_ID.ne(p.deviceId)))
        }
        hub.kick(p.userId, REVOKED) { it.deviceId != p.deviceId }
        ended.publish(hub)
        db.logAttempt("password_change", "ok", p.userId, ip)
        mail.securityNotice(p.userId, MailTemplates.Kind.PASSWORD_CHANGED)
    }

    /** Admin password reset (D10, used while no SMTP is configured). Signs the user out everywhere. */
    suspend fun setPassword(p: Principal, userId: Long, r: SetPassword) {
        validatePassword(r.password)
        val hash = withContext(Dispatchers.Default) { Passwords.hash(r.password) }
        val ended = db.tx { dsl ->
            requireServerAdmin(dsl, p.userId)
            if (dsl.update(USERS).set(USERS.PASSWORD_HASH, hash).where(USERS.ID.eq(userId), USERS.IS_AGENT.isFalse).execute() == 0) throw notFound("user not found")
            dsl.deleteFrom(PUSH_REGISTRATIONS).where(PUSH_REGISTRATIONS.USER_ID.eq(userId)).execute()
            endSessions(dsl, SESSIONS.USER_ID.eq(userId))
        }
        hub.kick(userId, REVOKED) { true }
        ended.publish(hub)
        mail.securityNotice(userId, MailTemplates.Kind.PASSWORD_RESET_BY_ADMIN)
    }

    suspend fun setServerScopes(p: Principal, userId: Long, r: SetScopes) {
        val scopes = r.scopesList.toSet()
        if (!Scopes.SERVER.containsAll(scopes)) throw invalid("unknown server scope")
        if (userId == p.userId && Scopes.SERVER_ADMIN !in scopes) throw invalid("you cannot drop your own ${Scopes.SERVER_ADMIN}")
        db.tx { dsl ->
            requireServerAdmin(dsl, p.userId)
            if (!dsl.fetchExists(USERS, USERS.ID.eq(userId), USERS.IS_AGENT.isFalse)) throw notFound("user not found")
            dsl.deleteFrom(SERVER_GRANTS).where(SERVER_GRANTS.USER_ID.eq(userId)).execute()
            grantServerScopes(dsl, userId, scopes)
        }
    }

    /** Deletes sessions past their idle limit and invites expired for a day. Runs periodically. */
    suspend fun cleanup() = db.tx { dsl ->
        dsl.deleteFrom(INVITES).where(INVITES.EXPIRES_AT.lt(now() - DAY)).execute()
        endSessions(dsl, SESSIONS.LAST_USED_AT.lt(now() - idleMillis)
            .and(SESSIONS.USER_ID.notIn(dsl.select(USERS.ID).from(USERS).where(USERS.IS_BOT.isTrue))))
    }.publish(hub)

    private fun grantServerScopes(dsl: DSLContext, userId: Long, scopes: Set<String>) {
        if (scopes.isEmpty()) return
        val insert = dsl.insertInto(SERVER_GRANTS, SERVER_GRANTS.USER_ID, SERVER_GRANTS.SCOPE)
        scopes.forEach { insert.values(userId, it) }
        insert.execute()
    }

    private fun issue(dsl: DSLContext, user: UsersRecord, deviceName: String): AuthResult {
        val (deviceId, token) = issueSession(dsl, user.id, deviceName)
        return AuthResult.newBuilder().setToken(token).setUser(user.toProto()).setDeviceId(deviceId).build()
    }

    private fun validatePassword(password: String) {
        if (password.length !in 8..256) throw invalid("password must be 8 to 256 characters")
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
        val DUMMY_HASH = Passwords.hash("dummy-password")
        val REVOKED = CloseReason(CloseReason.Codes.VIOLATED_POLICY, "session revoked")
    }
}

private val adjectives = listOf(
    "bold", "brave", "bright", "brilliant", "calm", "cheerful", "clever", "cool",
    "curious", "eager", "friendly", "gentle", "happy", "jolly", "kind", "lively",
    "lucky", "merry", "mighty", "playful", "proud", "quick", "quiet", "shiny",
    "smart", "snowy", "sunny", "swift", "tiny", "warm", "wild", "wise",
)
private val animals = listOf(
    "bear", "beaver", "bunny", "cat", "deer", "dog", "dolphin", "duck",
    "eagle", "fox", "frog", "gecko", "giraffe", "hedgehog", "koala", "lion",
    "numbat", "otter", "owl", "panda", "parrot", "penguin", "rabbit", "seal",
    "sparrow", "squirrel", "swan", "tiger", "turtle", "whale", "wolf", "zebra",
)

private fun randomHandle() = "${adjectives.random()}_${animals.random()}_${(1000..9999).random()}"

val HANDLE = Regex("[a-z0-9_.-]{2,32}")
val EMAIL = Regex("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")

/** Creates a device with one session; returns (device id, token). The token is only ever returned, never stored. */
fun issueSession(dsl: DSLContext, userId: Long, deviceName: String): Pair<Long, String> {
    val now = now()
    val deviceId = dsl.insertInto(DEVICES)
        .set(DEVICES.USER_ID, userId)
        .set(DEVICES.NAME, deviceName.ifBlank { "device" }.take(64))
        .set(DEVICES.CREATED_AT, now)
        .returning(DEVICES.ID).fetchOne()!!.id
    val token = Tokens.new()
    dsl.insertInto(SESSIONS)
        .set(SESSIONS.TOKEN_HASH, Tokens.hash(token))
        .set(SESSIONS.USER_ID, userId)
        .set(SESSIONS.DEVICE_ID, deviceId)
        .set(SESSIONS.CREATED_AT, now)
        .set(SESSIONS.LAST_USED_AT, now)
        .execute()
    return deviceId to token
}

fun UsersRecord.toProto(): User = User.newBuilder()
    .setId(id).setHandle(handle).setDisplayName(displayName).setIsBot(isBot).setIsAgent(isAgent).build()

/** Fixed-window counter per key. */
// shortcut: in-process only, so limits are per node; move to PostgreSQL when running multi-node (D2).
class RateLimiter(private val max: Int, private val windowMillis: Long) {
    private class Window(val start: Long, var count: Int)
    private val windows = ConcurrentHashMap<String, Window>()

    /** Counts one attempt; false if the key is over its limit. */
    fun hit(key: String): Boolean {
        val now = now()
        val w = windows.compute(key) { _, w -> if (w == null || now - w.start >= windowMillis) Window(now, 1) else w.apply { count++ } }!!
        if (windows.size > 100_000) windows.values.removeIf { now - it.start >= windowMillis }
        return w.count <= max
    }

    fun blocked(key: String): Boolean {
        val w = windows[key] ?: return false
        return now() - w.start < windowMillis && w.count >= max
    }
}

object Tokens {
    private val random = SecureRandom()
    fun new(): String = ByteArray(32).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    fun hash(token: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.toByteArray()))
}

// PBKDF2 ships with the JDK; 600k iterations follows OWASP's PBKDF2-HMAC-SHA256 guidance.
object Passwords {
    private const val ITERATIONS = 600_000
    private val random = SecureRandom()
    private val b64 = Base64.getEncoder()

    fun hash(password: String): String {
        val salt = ByteArray(16).also(random::nextBytes)
        return "pbkdf2-sha256$$ITERATIONS$${b64.encodeToString(salt)}$${b64.encodeToString(derive(password, salt, ITERATIONS))}"
    }

    fun verify(password: String, stored: String): Boolean {
        val parts = stored.split('$')
        if (parts.size != 4 || parts[0] != "pbkdf2-sha256") return false
        val salt = Base64.getDecoder().decode(parts[2])
        val expected = Base64.getDecoder().decode(parts[3])
        return MessageDigest.isEqual(expected, derive(password, salt, parts[1].toInt()))
    }

    private fun derive(password: String, salt: ByteArray, iterations: Int): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(password.toCharArray(), salt, iterations, 256)).encoded
}
