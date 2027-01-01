package me.startupme.orbits

/** Sign-in and password attempts. Unknown names are not stored: people type passwords into that field. */
internal suspend fun Db.logAttempt(action: String, result: String, userId: Long?, ip: String) = tx {
    it.execute("insert into login_log (at, action, result, user_id, source_ip) values (?, ?, ?, ?, ?)", now(), action, result, userId, ipLiteral(ip))
    Unit
}

/** Reverse DNS names and garbage are not addresses. */
internal fun ipLiteral(host: String): String? = host.takeIf {
    it.length in 2..45 && ('.' in it || ':' in it) && it.all { c -> c in "0123456789ABCDEFabcdef:." }
}
