package me.startupme.orbits

import java.security.MessageDigest
import me.startupme.orbits.db.Tables.PWA_RELEASE
import me.startupme.orbits.proto.v1.PwaReleaseAnnouncement
import org.jooq.impl.DSL

internal val stablePwaVersion = Regex("(0|[1-9][0-9]{0,8})(\\.(0|[1-9][0-9]{0,8})){2}")

class PwaRelease(private val db: Db, private val settings: Settings) {
    suspend fun latest(): PwaReleaseAnnouncement? = db.tx { dsl ->
        dsl.selectFrom(PWA_RELEASE).fetchOne()?.let {
            PwaReleaseAnnouncement.newBuilder().setVersion(it.version).setNotes(it.notes).build()
        }
    } ?: settings.pwaLatestVersion?.let { PwaReleaseAnnouncement.newBuilder().setVersion(it).build() }

    suspend fun announce(authorization: String?, release: PwaReleaseAnnouncement) {
        val secret = settings.pwaReleaseToken ?: throw notFound("PWA release webhook is disabled")
        val given = authorization?.removePrefix("Bearer ")
        if (given == null || given == authorization || !MessageDigest.isEqual(given.toByteArray(), secret.toByteArray())) {
            throw unauthenticated("invalid release webhook token")
        }
        val version = release.version
        if (!stablePwaVersion.matches(version)) throw invalid("version must be a stable MAJOR.MINOR.PATCH version")
        val notes = release.notes.trim()
        if (notes.length > 500 || '\u0000' in notes) throw invalid("notes must be public plain text of at most 500 UTF-16 code units")
        db.tx { dsl ->
            // An old release can't replace newer notes; an existing version can only fill in missing notes.
            val advances = DSL.condition("string_to_array({0}, '.')::int[] < string_to_array({1}, '.')::int[]", PWA_RELEASE.VERSION, DSL.`val`(version))
            dsl.insertInto(PWA_RELEASE).set(PWA_RELEASE.SINGLETON, true).set(PWA_RELEASE.VERSION, version).set(PWA_RELEASE.NOTES, notes)
                .onConflict(PWA_RELEASE.SINGLETON).doUpdate().set(PWA_RELEASE.VERSION, version).set(PWA_RELEASE.NOTES, notes)
                .where(if (notes.isEmpty()) advances else advances.or(PWA_RELEASE.VERSION.eq(version).and(PWA_RELEASE.NOTES.eq(""))))
                .execute()
        }
    }
}
