package me.startupme.orbits

import java.security.MessageDigest
import me.startupme.orbits.db.Tables.PWA_RELEASE
import org.jooq.impl.DSL

internal val stablePwaVersion = Regex("(0|[1-9][0-9]{0,8})(\\.(0|[1-9][0-9]{0,8})){2}")

class PwaRelease(private val db: Db, private val settings: Settings) {
    suspend fun latest(): String? = db.tx { dsl ->
        dsl.select(PWA_RELEASE.VERSION).from(PWA_RELEASE).fetchOne(PWA_RELEASE.VERSION)
    } ?: settings.pwaLatestVersion

    suspend fun announce(authorization: String?, version: String) {
        val secret = settings.pwaReleaseToken ?: throw notFound("PWA release webhook is disabled")
        val given = authorization?.removePrefix("Bearer ")
        if (given == null || given == authorization || !MessageDigest.isEqual(given.toByteArray(), secret.toByteArray())) {
            throw unauthenticated("invalid release webhook token")
        }
        if (!stablePwaVersion.matches(version)) throw invalid("version must be a stable MAJOR.MINOR.PATCH version")
        db.tx { dsl ->
            // A retry of an old release can't overwrite a newer announcement, even on another core node.
            dsl.insertInto(PWA_RELEASE).set(PWA_RELEASE.SINGLETON, true).set(PWA_RELEASE.VERSION, version)
                .onConflict(PWA_RELEASE.SINGLETON).doUpdate().set(PWA_RELEASE.VERSION, version)
                .where(DSL.condition("string_to_array({0}, '.')::int[] < string_to_array({1}, '.')::int[]", PWA_RELEASE.VERSION, DSL.`val`(version)))
                .execute()
        }
    }
}
