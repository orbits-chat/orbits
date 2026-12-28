package me.startupme.orbits

import io.ktor.http.HttpMethod
import me.startupme.orbits.proto.v1.SetPassword
import me.startupme.orbits.proto.v1.SetScopes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdminAuditTest {
    @Test
    fun `server handoff records outcomes and numeric targets without secrets`() = orbitsTest {
        val t = team("alice", "bob")
        val alice = t["alice"]
        val bob = t["bob"]
        val db = currentServices!!.db
        val scopes = "/v1/users/${bob.user.id}/scopes"
        val grant = SetScopes.newBuilder().addScopes(Scopes.SERVER_ADMIN).build()
        assertEquals(401, rest(HttpMethod.Get, "/v1/admin/stats").status.value)
        assertEquals(403, rest(HttpMethod.Put, scopes, bob.token, grant).status.value)
        assertEquals(200, rest(HttpMethod.Put, scopes, alice.token, grant).status.value)
        assertEquals(200, rest(HttpMethod.Get, "/v1/admin/users?query=alice@example.com", bob.token).status.value)
        assertEquals(200, rest(HttpMethod.Put, scopes, alice.token, SetScopes.getDefaultInstance()).status.value)
        assertEquals(403, rest(HttpMethod.Get, "/v1/admin/stats", bob.token).status.value)
        val password = "never-in-the-audit-table"
        assertEquals(200, rest(HttpMethod.Put, "/v1/users/${bob.user.id}/password", alice.token,
            SetPassword.newBuilder().setPassword(password).build()).status.value)
        val rows = db.tx { it.fetch("select * from admin_audit where action not like 'workspace.%' order by id") }
        assertEquals(listOf("user.scopes.set_admin", "user.scopes.set_admin", "server.users.list", "user.scopes.set_non_admin", "server.stats.read", "user.password.reset"), rows.map { it["action"] })
        assertEquals(listOf(403, 200, 200, 200, 403, 200), rows.map { it.get("status", Int::class.java) })
        assertEquals(bob.user.id, rows[0]["actor_id"])
        assertEquals(alice.user.id, rows[1]["actor_id"])
        assertEquals(bob.user.id, rows[1]["resource_id"])
        assertEquals(alice.user.id.toString(), rows[2]["returned_user_ids"])
        assertTrue(rows.all { (it["occurred_at"] as Long) > 0 })
        val dump = rows.formatJSON()
        for (secret in listOf(password, alice.token, bob.token, "example.com")) assertFalse(dump.contains(secret))
    }

    @Test
    fun `workspace delegation and deletion leave a trail even after removing the account`() = orbitsTest {
        val t = team("alice", "bob")
        val ws = t.workspace.id
        val actor = t["alice"]
        val target = t["bob"].user.id
        val path = "/v1/workspaces/$ws/members/$target/scopes"
        val grant = SetScopes.newBuilder().addScopes(Scopes.WORKSPACE_ADMIN).build()
        assertEquals(200, rest(HttpMethod.Put, path, actor.token, grant).status.value)
        assertEquals(403, rest(HttpMethod.Get, "/v1/admin/users", t["bob"].token).status.value)
        assertEquals(200, rest(HttpMethod.Delete, "/v1/admin/users/$target", actor.token).status.value)
        val rows = currentServices!!.db.tx { it.fetch("select * from admin_audit where subject_id=? or resource_id=? and action='user.delete' order by id", target, target) }
        assertEquals(listOf("workspace.member.scopes.set_admin", "user.delete"), rows.map { it["action"] })
        assertEquals(ws, rows[0]["resource_id"])
        assertEquals(target, rows[0]["subject_id"])
        assertTrue(rows.all { it["actor_id"] == actor.user.id && it.get("status", Int::class.java) == 200 })
    }

    @Test
    fun `only privileged member reads record the accounts disclosed`() = orbitsTest {
        val t = team("alice", "bob")
        val ws = t.workspace.id
        val bob = t["bob"]
        val path = "/v1/workspaces/$ws/members"
        for (user in listOf(bob, t["alice"])) {
            assertEquals(200, rest(HttpMethod.Get, path, user.token).status.value)
            assertEquals(200, rest(HttpMethod.Get, "$path/${bob.user.id}", user.token).status.value)
        }
        val rows = currentServices!!.db.tx { it.fetch("select * from admin_audit where action like 'workspace.member%' order by id") }
        assertEquals(2, rows.size)
        assertTrue(rows.all { it["actor_id"] == t["alice"].user.id && it["resource_id"] == ws })
        assertEquals("${t["alice"].user.id},${bob.user.id}", rows[0]["returned_user_ids"])
        assertEquals(bob.user.id, rows[1]["subject_id"])
    }
}
