package me.startupme.orbits

import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.parameters
import me.startupme.orbits.proto.v1.AppCreated
import me.startupme.orbits.proto.v1.AuthorizeRequest
import me.startupme.orbits.proto.v1.AuthorizeResult
import me.startupme.orbits.proto.v1.CreateApp
import me.startupme.orbits.proto.v1.CreateWorkspace
import me.startupme.orbits.proto.v1.DeleteAccount
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.SetScopes
import me.startupme.orbits.proto.v1.Workspace
import java.net.InetAddress
import java.net.UnknownHostException
import java.net.spi.InetAddressResolver
import java.net.spi.InetAddressResolverProvider
import java.util.ServiceLoader
import java.util.stream.Stream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SecurityTest {
    @Test
    fun `a replayed authorization code revokes the token it issued`() = orbitsTest {
        val t = team("alice")
        val alice = t["alice"]
        val app = rest(HttpMethod.Post, "/v1/apps", alice.token, CreateApp.newBuilder().setName("Sync").addRedirectUris("https://app.test/cb")
            .addScopes(Scopes.CHANNELS_CREATE).build()).parse(AppCreated.newBuilder()).build()
        val code = rest(HttpMethod.Post, "/v1/oauth/authorize", alice.token, AuthorizeRequest.newBuilder().setClientId(app.app.clientId)
            .setRedirectUri("https://app.test/cb").setWorkspaceId(t.workspace.id).build()).parse(AuthorizeResult.newBuilder()).redirectUrl
            .substringAfter("code=").substringBefore("&").let { java.net.URLDecoder.decode(it, Charsets.UTF_8) }
        suspend fun exchange() = client.submitForm("/oauth/token", parameters {
            append("grant_type", "authorization_code"); append("code", code); append("redirect_uri", "https://app.test/cb")
            append("client_id", app.app.clientId); append("client_secret", app.clientSecret)
        })
        val token = Regex("\"access_token\":\\s*\"([^\"]+)\"").find(exchange().bodyAsText())!!.groupValues[1]
        assertEquals(200, rest(HttpMethod.Get, "/v1/me", token).status.value)

        val replay = exchange()
        assertEquals(400, replay.status.value)
        assertTrue(replay.bodyAsText().contains("invalid_grant"))
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", token).status.value) // whoever replays it may hold the token too
    }

    @Test
    fun `guarded hosts never resolve to private addresses`() {
        val public = InetAddress.getByAddress("example.test", byteArrayOf(93, -72, -40, 34))
        val private = InetAddress.getByAddress("example.test", byteArrayOf(10, 0, 0, 7))
        fun resolver(vararg answer: InetAddress) = GuardedResolver(object : InetAddressResolver {
            override fun lookupByName(host: String, policy: InetAddressResolver.LookupPolicy): Stream<InetAddress> = Stream.of(*answer)
            override fun lookupByAddress(addr: ByteArray) = "example.test"
        })
        val any = InetAddressResolver.LookupPolicy.of(InetAddressResolver.LookupPolicy.IPV4)
        assertEquals(2, resolver(public, private).lookupByName("rebind.test", any).count()) // not guarded: as usual
        SsrfGuard.during("Rebind.TEST.") {
            assertEquals(listOf(public), resolver(public, private).lookupByName("rebind.test", any).toList())
            assertFailsWith<UnknownHostException> { resolver(private).lookupByName("rebind.test", any) }
        }
        assertEquals(false, SsrfGuard.isGuarded("rebind.test"))
        assertTrue(ServiceLoader.load(InetAddressResolverProvider::class.java).any { it is GuardedResolverProvider }) // installed JVM-wide
    }

    @Test
    fun `a workspace never loses its last admin while people remain`() = orbitsTest(Settings(openWorkspaceCreation = true)) {
        val t = team("alice", "bob", "carol")
        val (alice, bob, carol) = Triple(t["alice"], t["bob"], t["carol"])
        // carol runs a workspace of her own, with bob in it
        val ws = rest(HttpMethod.Post, "/v1/workspaces", carol.token, CreateWorkspace.newBuilder().setName("carol's").build()).parse(Workspace.newBuilder()).build()
        rest(HttpMethod.Post, "/v1/invites/${invite(carol.token, ws.id)}/accept", bob.token).parse(Workspace.newBuilder())

        assertEquals(400, rest(HttpMethod.Delete, "/v1/workspaces/${ws.id}/members/${carol.user.id}", carol.token).status.value) // leave
        assertEquals(400, rest(HttpMethod.Put, "/v1/workspaces/${ws.id}/members/${carol.user.id}/scopes", alice.token, // server admin demotes her
            SetScopes.newBuilder().addScopes(Scopes.CHANNELS_CREATE).build()).status.value)
        val deletion = rest(HttpMethod.Delete, "/v1/me", carol.token, DeleteAccount.newBuilder().setPassword(PASSWORD).build())
        assertEquals(400, deletion.status.value)
        assertTrue(deletion.bodyAsText().contains("last admin of carol")) // names the workspace

        rest(HttpMethod.Put, "/v1/workspaces/${ws.id}/members/${bob.user.id}/scopes", carol.token,
            SetScopes.newBuilder().addScopes(Scopes.WORKSPACE_ADMIN).build()).parse(Ok.newBuilder())
        rest(HttpMethod.Delete, "/v1/workspaces/${ws.id}/members/${carol.user.id}", carol.token).parse(Ok.newBuilder()) // now she can go
    }
}
