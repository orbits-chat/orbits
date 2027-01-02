package me.startupme.orbits

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.flywaydb.core.Flyway
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL

class Db private constructor(private val ds: HikariDataSource) : AutoCloseable {
    private val dsl = DSL.using(ds, SQLDialect.POSTGRES)
    val words = WordFilter()

    // JDBC blocks; cap parallelism at the pool size so coroutines queue instead of threads (D1).
    private val dispatcher = Dispatchers.IO.limitedParallelism(ds.maximumPoolSize)

    suspend fun <T> tx(block: (DSLContext) -> T): T = withContext(dispatcher) {
        val hooks = mutableListOf<() -> Unit>()
        val result = try {
            afterCommitHooks.set(hooks)
            dsl.transactionResult { cfg -> block(cfg.dsl()) }
        } finally {
            afterCommitHooks.remove()
        }
        hooks.forEach { it() } // committed; a rolled-back transaction threw above and runs none
        result
    }

    override fun close() = ds.close()

    companion object {
        fun connect(url: String, user: String, password: String, poolSize: Int = 20): Db {
            val ds = HikariDataSource(HikariConfig().apply {
                jdbcUrl = url
                username = user
                this.password = password
                maximumPoolSize = poolSize
            })
            Flyway.configure().dataSource(ds).load().migrate()
            return Db(ds)
        }
    }
}

fun DataAccessException.isUniqueViolation() = sqlState() == "23505"

private val afterCommitHooks = ThreadLocal<MutableList<() -> Unit>?>()

/** Runs [hook] once the current Db.tx commits (at once outside a transaction). The tx block runs on one thread. */
fun afterCommit(hook: () -> Unit) {
    afterCommitHooks.get()?.add(hook) ?: hook()
}
