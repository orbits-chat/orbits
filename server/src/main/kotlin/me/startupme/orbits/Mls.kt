package me.startupme.orbits

import com.google.protobuf.ByteString
import me.startupme.orbits.db.Tables.DEVICES
import me.startupme.orbits.db.Tables.JOIN_REQUESTS
import me.startupme.orbits.db.Tables.KEY_PACKAGES
import me.startupme.orbits.db.Tables.MEMBERS
import me.startupme.orbits.db.Tables.MLS_WELCOMES
import me.startupme.orbits.db.Tables.SESSIONS
import me.startupme.orbits.proto.v1.AckWelcomes
import me.startupme.orbits.proto.v1.DeviceAdded
import me.startupme.orbits.proto.v1.JoinRequested
import me.startupme.orbits.proto.v1.ListUserDevices
import me.startupme.orbits.proto.v1.PublishIdentityKey
import me.startupme.orbits.proto.v1.RequestJoin
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.UserDevices
import me.startupme.orbits.proto.v1.ClaimKeyPackages
import me.startupme.orbits.proto.v1.KeyPackages
import me.startupme.orbits.proto.v1.MlsWelcome
import me.startupme.orbits.proto.v1.UploadKeyPackages

/** MLS KeyPackages and Welcome mailboxes (D7). Bytes are stored and handed out, never parsed. */
class Mls(private val db: Db, private val hub: Hub) {

    /** docs/e2ee-devices.md 4.1: the device's lifelong MLS signature key. The first publish announces the device. */
    suspend fun publishIdentityKey(p: Principal, r: PublishIdentityKey) {
        if (r.signatureKey.isEmpty || r.signatureKey.size() > 256) throw invalid("signature_key must be 1 to 256 bytes")
        val key = r.signatureKey.toByteArray()
        val audience = db.tx { dsl ->
            val current = dsl.select(DEVICES.SIGNATURE_KEY).from(DEVICES).where(DEVICES.ID.eq(p.deviceId)).fetchOne(DEVICES.SIGNATURE_KEY)
            if (current != null) {
                if (!current.contentEquals(key)) throw invalid("this device already has a different identity key; a reinstall is a new device")
                return@tx null // the same key again: nothing changes
            }
            dsl.update(DEVICES).set(DEVICES.SIGNATURE_KEY, key).where(DEVICES.ID.eq(p.deviceId)).execute()
            e2eeAudience(dsl, p.userId)
        } ?: return
        hub.publish(audience, ServerFrame.newBuilder().setDeviceAdded(DeviceAdded.newBuilder()
            .setUserId(p.userId).setDeviceId(p.deviceId).setSignatureKey(r.signatureKey)).build())
    }

    /** Signed-in devices of users who share a workspace with the caller; consumes nothing. */
    suspend fun devices(p: Principal, r: ListUserDevices): UserDevices {
        if (r.userIdsCount > MAX_CLAIM) throw invalid("at most $MAX_CLAIM users")
        return db.tx { dsl ->
            val users = sharedWorkspaceUsers(dsl, p.userId, r.userIdsList.toSet())
            val rows = dsl.selectDistinct(DEVICES.ID, DEVICES.USER_ID, DEVICES.CREATED_AT, DEVICES.SIGNATURE_KEY).from(DEVICES)
                .join(SESSIONS).on(SESSIONS.DEVICE_ID.eq(DEVICES.ID))
                .where(DEVICES.USER_ID.`in`(users)).orderBy(DEVICES.USER_ID, DEVICES.ID).fetch()
            val fresh = dsl.select(KEY_PACKAGES.DEVICE_ID, org.jooq.impl.DSL.count()).from(KEY_PACKAGES)
                .where(KEY_PACKAGES.DEVICE_ID.`in`(rows.map { it.value1() }), KEY_PACKAGES.LAST_RESORT.isFalse)
                .groupBy(KEY_PACKAGES.DEVICE_ID).fetchMap(KEY_PACKAGES.DEVICE_ID, org.jooq.impl.DSL.count())
            UserDevices.newBuilder().addAllDevices(rows.map {
                UserDevices.UserDevice.newBuilder().setDeviceId(it.value1()).setUserId(it.value2()).setCreatedAt(it.value3())
                    .setSignatureKey(ByteString.copyFrom(it.value4() ?: ByteArray(0))).setKeyPackages(fresh[it.value1()] ?: 0).build()
            }).build()
        }
    }

    /** 4.3: a member's device outside the MLS group asks the others to add it. */
    suspend fun requestJoin(p: Principal, r: RequestJoin) {
        val members = db.tx { dsl ->
            val c = requireMember(dsl, r.conversationId, p.userId)
            if (!c.e2ee) throw invalid("join requests are for E2EE conversations")
            dsl.insertInto(JOIN_REQUESTS).set(JOIN_REQUESTS.CONVERSATION_ID, c.id).set(JOIN_REQUESTS.DEVICE_ID, p.deviceId)
                .set(JOIN_REQUESTS.USER_ID, p.userId).set(JOIN_REQUESTS.CREATED_AT, now()).onConflictDoNothing().execute()
            memberIds(dsl, c.id)
        }
        hub.publish(members, ServerFrame.newBuilder().setJoinRequested(JoinRequested.newBuilder()
            .setConversationId(r.conversationId).setUserId(p.userId).setDeviceId(p.deviceId)).build())
    }

    /** Open join requests in the caller's conversations from other devices; pushed after every Auth. */
    suspend fun pendingJoinRequests(p: Principal): List<JoinRequested> = db.tx { dsl ->
        dsl.select(JOIN_REQUESTS.CONVERSATION_ID, JOIN_REQUESTS.USER_ID, JOIN_REQUESTS.DEVICE_ID).from(JOIN_REQUESTS)
            .join(MEMBERS).on(MEMBERS.CONVERSATION_ID.eq(JOIN_REQUESTS.CONVERSATION_ID), MEMBERS.USER_ID.eq(p.userId))
            .where(JOIN_REQUESTS.DEVICE_ID.ne(p.deviceId)).orderBy(JOIN_REQUESTS.CREATED_AT).limit(500).fetch()
            .map { JoinRequested.newBuilder().setConversationId(it.value1()).setUserId(it.value2()).setDeviceId(it.value3()).build() }
    }

    suspend fun upload(p: Principal, r: UploadKeyPackages) {
        if (r.keyPackagesCount > MAX_UPLOAD) throw invalid("at most $MAX_UPLOAD key packages per call")
        val all = r.keyPackagesList + listOfNotNull(r.lastResort.takeUnless { it.isEmpty })
        if (all.any { it.isEmpty || it.size() > MAX_BYTES }) throw invalid("a key package must be 1 to $MAX_BYTES bytes")
        db.tx { dsl ->
            val held = dsl.fetchCount(KEY_PACKAGES, KEY_PACKAGES.DEVICE_ID.eq(p.deviceId), KEY_PACKAGES.LAST_RESORT.isFalse)
            if (held + r.keyPackagesCount > MAX_HELD) throw invalid("at most $MAX_HELD key packages per device")
            val now = now()
            for (kp in r.keyPackagesList) insert(dsl, p.deviceId, kp, lastResort = false, now)
            if (!r.lastResort.isEmpty) {
                dsl.deleteFrom(KEY_PACKAGES).where(KEY_PACKAGES.DEVICE_ID.eq(p.deviceId), KEY_PACKAGES.LAST_RESORT.isTrue).execute()
                insert(dsl, p.deviceId, r.lastResort, lastResort = true, now)
            }
        }
    }

    /** One KeyPackage per signed-in device of each requested user who shares a workspace with the caller. */
    suspend fun claim(p: Principal, r: ClaimKeyPackages): KeyPackages {
        if (r.userIdsCount > MAX_CLAIM) throw invalid("at most $MAX_CLAIM users")
        return db.tx { dsl ->
            val users = sharedWorkspaceUsers(dsl, p.userId, r.userIdsList.toSet())
            val devices = dsl.selectDistinct(DEVICES.ID, DEVICES.USER_ID).from(DEVICES)
                .join(SESSIONS).on(SESSIONS.DEVICE_ID.eq(DEVICES.ID))
                .where(DEVICES.USER_ID.`in`(users), DEVICES.ID.ne(p.deviceId))
                .fetch()
            val out = KeyPackages.newBuilder()
            for (d in devices) {
                val deviceId = d.value1()
                // SKIP LOCKED: two members adding the same device at once get different KeyPackages.
                val fresh = dsl.select(KEY_PACKAGES.ID, KEY_PACKAGES.DATA).from(KEY_PACKAGES)
                    .where(KEY_PACKAGES.DEVICE_ID.eq(deviceId), KEY_PACKAGES.LAST_RESORT.isFalse)
                    .orderBy(KEY_PACKAGES.ID).limit(1).forUpdate().skipLocked().fetchOne()
                val data = if (fresh != null) {
                    dsl.deleteFrom(KEY_PACKAGES).where(KEY_PACKAGES.ID.eq(fresh.value1())).execute()
                    fresh.value2()
                } else {
                    dsl.select(KEY_PACKAGES.DATA).from(KEY_PACKAGES)
                        .where(KEY_PACKAGES.DEVICE_ID.eq(deviceId), KEY_PACKAGES.LAST_RESORT.isTrue)
                        .fetchOne(KEY_PACKAGES.DATA)
                } ?: continue
                out.addItems(KeyPackages.DeviceKeyPackage.newBuilder()
                    .setUserId(d.value2()).setDeviceId(deviceId).setKeyPackage(ByteString.copyFrom(data)))
            }
            out.build()
        }
    }

    /** Welcomes this device has not acknowledged yet; pushed after every Auth. */
    suspend fun pendingWelcomes(p: Principal): List<MlsWelcome> = db.tx { dsl ->
        dsl.selectFrom(MLS_WELCOMES).where(MLS_WELCOMES.DEVICE_ID.eq(p.deviceId)).orderBy(MLS_WELCOMES.ID).fetch().map {
            MlsWelcome.newBuilder().setId(it.id).setConversationId(it.conversationId).setEpoch(it.epoch)
                .setWelcome(ByteString.copyFrom(it.data)).build()
        }
    }

    suspend fun ack(p: Principal, r: AckWelcomes) {
        db.tx { dsl -> dsl.deleteFrom(MLS_WELCOMES).where(MLS_WELCOMES.DEVICE_ID.eq(p.deviceId), MLS_WELCOMES.ID.`in`(r.idsList)).execute() }
    }

    /** Periodic: drop KeyPackages of signed-out devices and welcomes nobody picked up in 30 days. */
    suspend fun cleanup() = db.tx { dsl ->
        dsl.deleteFrom(KEY_PACKAGES).where(KEY_PACKAGES.DEVICE_ID.notIn(dsl.select(SESSIONS.DEVICE_ID).from(SESSIONS))).execute()
        dsl.deleteFrom(MLS_WELCOMES).where(MLS_WELCOMES.CREATED_AT.lt(now() - 30L * 24 * 3600 * 1000)).execute()
    }

    private fun insert(dsl: org.jooq.DSLContext, deviceId: Long, data: ByteString, lastResort: Boolean, now: Long) {
        dsl.insertInto(KEY_PACKAGES)
            .set(KEY_PACKAGES.DEVICE_ID, deviceId)
            .set(KEY_PACKAGES.DATA, data.toByteArray())
            .set(KEY_PACKAGES.LAST_RESORT, lastResort)
            .set(KEY_PACKAGES.CREATED_AT, now)
            .execute()
    }

    private companion object {
        const val MAX_UPLOAD = 100
        const val MAX_HELD = 200
        const val MAX_CLAIM = 100
        const val MAX_BYTES = 16 * 1024
    }
}
