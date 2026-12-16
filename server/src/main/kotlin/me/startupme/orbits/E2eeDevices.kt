package me.startupme.orbits

import me.startupme.orbits.db.Tables.CONVERSATIONS
import me.startupme.orbits.db.Tables.DEVICES
import me.startupme.orbits.db.Tables.JOIN_REQUESTS
import me.startupme.orbits.db.Tables.KEY_PACKAGES
import me.startupme.orbits.db.Tables.MEMBERS
import me.startupme.orbits.db.Tables.MLS_WELCOMES
import me.startupme.orbits.db.Tables.SESSIONS
import me.startupme.orbits.proto.v1.DeviceRemoved
import me.startupme.orbits.proto.v1.ServerFrame
import org.jooq.Condition
import org.jooq.DSLContext

/** Pushes to send once the transaction that decided them has committed. */
class AfterCommit(private val pushes: List<Pair<Collection<Long>, ServerFrame>>) {
    fun publish(hub: Hub) = pushes.forEach { (to, frame) -> hub.publish(to, frame) }
}

/**
 * Ends the sessions matching [condition] (every sign-out goes through here): the devices' MLS material goes in the
 * same transaction, and E2EE peers are told so they commit the removal (docs/e2ee-devices.md 4.2).
 * A crash before publishing loses no state: clients catch up with ListUserDevices after reconnecting.
 */
fun endSessions(dsl: DSLContext, condition: Condition): AfterCommit {
    val ended = dsl.select(SESSIONS.USER_ID, SESSIONS.DEVICE_ID).from(SESSIONS).where(condition).fetch().map { it.value1() to it.value2() }.distinct()
    dsl.deleteFrom(SESSIONS).where(condition).execute()
    if (ended.isEmpty()) return AfterCommit(emptyList())
    val devices = ended.map { it.second }
    dsl.deleteFrom(KEY_PACKAGES).where(KEY_PACKAGES.DEVICE_ID.`in`(devices)).execute()
    dsl.deleteFrom(MLS_WELCOMES).where(MLS_WELCOMES.DEVICE_ID.`in`(devices)).execute()
    dsl.deleteFrom(JOIN_REQUESTS).where(JOIN_REQUESTS.DEVICE_ID.`in`(devices)).execute()
    val keyed = dsl.select(DEVICES.ID).from(DEVICES).where(DEVICES.ID.`in`(devices), DEVICES.SIGNATURE_KEY.isNotNull).fetchSet(DEVICES.ID)
    return AfterCommit(ended.filter { it.second in keyed }.groupBy({ it.first }, { it.second }).flatMap { (user, gone) ->
        val audience = e2eeAudience(dsl, user)
        gone.map { audience to ServerFrame.newBuilder().setDeviceRemoved(DeviceRemoved.newBuilder().setUserId(user).setDeviceId(it)).build() }
    })
}

/** Who must hear about [userId]'s devices: the user, and every member of an E2EE conversation they are in. */
fun e2eeAudience(dsl: DSLContext, userId: Long): Set<Long> {
    val mine = MEMBERS.`as`("mine")
    val theirs = MEMBERS.`as`("theirs")
    return dsl.selectDistinct(theirs.USER_ID).from(mine)
        .join(CONVERSATIONS).on(CONVERSATIONS.ID.eq(mine.CONVERSATION_ID), CONVERSATIONS.E2EE.isTrue)
        .join(theirs).on(theirs.CONVERSATION_ID.eq(mine.CONVERSATION_ID))
        .where(mine.USER_ID.eq(userId)).fetchSet(theirs.USER_ID) + userId
}
