package me.startupme.orbits

import com.google.protobuf.Message
import io.ktor.http.HttpMethod
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.routing.RoutingCall
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import me.startupme.orbits.proto.v1.AdminApps
import me.startupme.orbits.proto.v1.AdminUsers
import me.startupme.orbits.proto.v1.AdminWorkspaces
import me.startupme.orbits.proto.v1.Member
import me.startupme.orbits.proto.v1.Members

// Only server-defined actions and numeric path parameters. Never log requests, searches or error text.
internal suspend fun RoutingCall.auditAdmin(db: Db, actor: Principal, action: String, workspace: Long?, run: suspend () -> Message): Message {
    val resource = workspace ?: pathParameters["id"]?.toLongOrNull()
    val subject = (pathParameters["uid"] ?: pathParameters["app"] ?: pathParameters["runner"])?.toLongOrNull()
    if (action == "workspace.member.remove" && subject == actor.userId) return run() // voluntary leave
    val address = request.origin.remoteHost.takeIf { host ->
        host.length in 2..45 && ('.' in host || ':' in host) && host.all { it in "0123456789ABCDEFabcdef:." }
    }
    val started = now()
    suspend fun insert(status: Int?, users: String?) = db.tx { dsl ->
        dsl.fetchSingle("""insert into admin_audit(occurred_at,actor_id,source_ip,action,resource_id,subject_id,status,returned_user_ids)
            values (?,?,?,?,?,?,?,?) returning id""", started, actor.userId, address, action, resource, subject, status, users).get(0, Long::class.java)
    }

    // Persist intent before mutations. A crash leaves status NULL, never an invented success.
    val attempt = if (request.httpMethod == HttpMethod.Get) null else insert(null, null)
    var status = 500
    var result: Message? = null
    try {
        result = run()
        status = 200
        return result
    } catch (e: ApiError) {
        status = e.httpStatus().value
        throw e
    } finally {
        withContext(NonCancellable) {
            if (attempt != null) {
                db.tx { it.execute("update admin_audit set status=? where id=? and status is null", status, attempt) }
            } else {
                val users = when (val response = result) {
                    is me.startupme.orbits.proto.v1.AbuseReports -> response.reportsList.flatMap { listOf(it.reporterId, it.submission.userId) }.distinct()
                    is AdminUsers -> response.usersList.map { it.user.id }
                    is AdminApps -> response.appsList.map { it.owner.id }
                    is AdminWorkspaces -> response.workspacesList.map { it.createdBy }
                    is Members -> response.membersList.filter { it.email.isNotEmpty() }.map { it.user.id }
                    is Member -> listOfNotNull(response.user.id.takeIf { response.email.isNotEmpty() })
                    else -> emptyList()
                }
                // Ordinary member directory reads don't expose admin-only data.
                if (users.isNotEmpty() || (result !is Members && result !is Member)) {
                    insert(status, users.takeIf { it.isNotEmpty() }?.joinToString(","))
                }
            }
        }
    }
}
