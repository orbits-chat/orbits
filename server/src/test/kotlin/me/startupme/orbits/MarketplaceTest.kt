package me.startupme.orbits

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import me.startupme.orbits.proto.v1.AddManifestApp
import me.startupme.orbits.proto.v1.AppCreated
import me.startupme.orbits.proto.v1.AppLevel
import me.startupme.orbits.proto.v1.AppSettingsLink
import me.startupme.orbits.proto.v1.AppSettingsSession
import me.startupme.orbits.proto.v1.AuthResult
import me.startupme.orbits.proto.v1.AuthorizeRequest
import me.startupme.orbits.proto.v1.AuthorizeResult
import me.startupme.orbits.proto.v1.Catalog
import me.startupme.orbits.proto.v1.CatalogEntry
import me.startupme.orbits.proto.v1.CreateApp
import me.startupme.orbits.proto.v1.CreateWorkspace
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.OAuthToken
import me.startupme.orbits.proto.v1.RegisterApp
import me.startupme.orbits.proto.v1.RegisteredApp
import me.startupme.orbits.proto.v1.RedeemAppSettings
import me.startupme.orbits.proto.v1.SetScopes
import me.startupme.orbits.proto.v1.Workspace
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** docs/marketplace.md: manifests, self-registration, catalogs and ORBITS_APP_POLICY. */
class MarketplaceTest {
    /** An app's web server: serves manifests (and a global index) and holds the app's signing key. */
    private class FakeApp : AutoCloseable {
        val pages = ConcurrentHashMap<String, String>()
        private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val publicKey: String = Base64.getEncoder().encodeToString(keys.public.encoded.takeLast(32).toByteArray())
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val body = pages[ex.requestURI.path]?.toByteArray()
                ex.sendResponseHeaders(if (body == null) 404 else 200, body?.size?.toLong() ?: -1); body?.let { ex.responseBody.write(it) }; ex.close()
            }
            start()
        }
        val base = "http://127.0.0.1:${server.address.port}"

        fun manifest(path: String, id: String, name: String = "Summary", key: String = publicKey, redirect: String = "$base/callback",
                     settings: String = ""): String {
            pages[path] = """{"manifest_version":1,"id":"$id","name":"$name","description":"sums up","install_url":"$base/install","settings_url":"$settings",
                "redirect_uris":["$redirect"],"scopes":["channels:create"],"categories":["ai"],"registration_key":"$key"}"""
            return base + path
        }

        fun sign(manifestUrl: String, at: Long = now()): RegisterApp {
            val message = "orbits-app-registration\n$manifestUrl\n${Settings().publicUrl}\n$at".toByteArray()
            val signature = Signature.getInstance("Ed25519").run { initSign(keys.private); update(message); sign() }
            return RegisterApp.newBuilder().setManifestUrl(manifestUrl).setTimestamp(at).setSignature(Base64.getEncoder().encodeToString(signature)).build()
        }

        override fun close() = server.stop(0)
    }

    private val settings = Settings(webhookAllowPrivate = true) // the fake app is on localhost

    private suspend fun ApplicationTestBuilder.register(r: RegisterApp) = rest(HttpMethod.Post, "/oauth/register", body = r)

    private suspend fun ApplicationTestBuilder.authorize(who: AuthResult, clientId: String, redirect: String, workspaceId: Long) =
        rest(HttpMethod.Post, "/v1/oauth/authorize", who.token, AuthorizeRequest.newBuilder().setClientId(clientId).setRedirectUri(redirect)
            .setWorkspaceId(workspaceId).build())

    /** carol: admin of the team's workspace, not a server admin. */
    private suspend fun ApplicationTestBuilder.workspaceAdmin(t: Team, handle: String): AuthResult = t[handle].also {
        rest(HttpMethod.Put, "/v1/workspaces/${t.workspace.id}/members/${it.user.id}/scopes", t["alice"].token,
            SetScopes.newBuilder().addScopes(Scopes.WORKSPACE_ADMIN).build()).parse(Ok.newBuilder())
    }

    @Test
    fun `an app offered by the server registers itself with a signature, and workspace admins install it`() = FakeApp().use { app ->
        orbitsTest(settings) {
            val t = team("alice", "carol", "bob")
            val carol = workspaceAdmin(t, "carol")
            val invalidUrl = app.manifest("/wrong.json", "me.startupme.wrong", settings = "https://elsewhere.test/settings")
            assertEquals(400, rest(HttpMethod.Post, "/v1/admin/catalog", t["alice"].token,
                AddManifestApp.newBuilder().setManifestUrl(invalidUrl).build()).status.value)
            val url = app.manifest("/summary/manifest.json", "me.startupme.summary", settings = "${app.base}/settings")

            assertEquals(403, register(app.sign(url)).status.value) // not offered here yet (policy: approved)
            val offered = rest(HttpMethod.Post, "/v1/admin/catalog", t["alice"].token, AddManifestApp.newBuilder().setManifestUrl(url).build())
                .parse(CatalogEntry.newBuilder())
            assertEquals(AppLevel.SERVER, offered.level)
            assertEquals(403, rest(HttpMethod.Post, "/v1/admin/catalog", carol.token, AddManifestApp.newBuilder().setManifestUrl(url).build()).status.value)

            assertEquals(400, register(app.sign(url, at = now() - 10 * 60_000)).status.value) // a stale timestamp
            val other = FakeApp()
            assertEquals(403, register(other.sign(url)).status.value) // signed by someone else's key
            other.close()
            val request = app.sign(url, at = now() - 1)
            val creds = register(request).parse(RegisteredApp.newBuilder()).build()
            assertEquals(offered.app.clientId, creds.clientId)
            assertEquals(403, register(request).status.value)

            // carol installs it with the original credentials: the rejected registration did not rotate the secret.
            val code = authorize(carol, creds.clientId, "${app.base}/callback", t.workspace.id).parse(AuthorizeResult.newBuilder())
                .redirectUrl.substringAfter("code=").substringBefore("&").let { java.net.URLDecoder.decode(it, Charsets.UTF_8) }
            val token = client.submitForm("/oauth/token", parameters {
                append("grant_type", "authorization_code"); append("code", code); append("redirect_uri", "${app.base}/callback")
                append("client_id", creds.clientId); append("client_secret", creds.clientSecret)
            })
            assertEquals(200, token.status.value)

            // the catalog shows it installed, with an install link that carries the server and workspace
            val entry = rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/catalog", carol.token).parse(Catalog.newBuilder()).entriesList
                .single { it.app.clientId == creds.clientId }
            assertTrue(entry.installed && entry.installable)
            assertTrue(entry.installUrl.startsWith("${app.base}/install?server=") && entry.installUrl.endsWith("&workspace_id=${t.workspace.id}"))
            assertEquals("Summary", entry.manifest.name)
            assertTrue(entry.settingsAvailable)
            val path = "/v1/workspaces/${t.workspace.id}/apps/${entry.app.id}/settings"
            assertEquals(403, rest(HttpMethod.Post, path, t["bob"].token).status.value)
            val link = rest(HttpMethod.Post, path, carol.token).parse(AppSettingsLink.newBuilder()).url
            assertTrue(link.startsWith("${app.base}/settings?server=") && "workspace_id=${t.workspace.id}" in link)
            val settingsCode = RedeemAppSettings.newBuilder().setCode(link.substringAfter("settings_code=")).build()
            val redeemPath = "/v1/apps/settings/redeem"
            val botToken = OAuthToken.newBuilder().also { jsonParser.merge(token.bodyAsText(), it) }.accessToken
            assertEquals(403, rest(HttpMethod.Post, redeemPath, carol.token, settingsCode).status.value)
            val session = rest(HttpMethod.Post, redeemPath, botToken, settingsCode).parse(AppSettingsSession.newBuilder())
            assertEquals(carol.user.id, session.userId)
            assertEquals(t.workspace.id, session.workspaceId)
            assertEquals(404, rest(HttpMethod.Post, redeemPath, botToken, settingsCode).status.value)

            // registering again rotates the secret; another origin cannot take the id
            val again = register(app.sign(url, at = request.timestamp + 1)).parse(RegisteredApp.newBuilder()).build()
            assertEquals(creds.clientId, again.clientId)
            assertTrue(again.clientSecret != creds.clientSecret)
            val thief = FakeApp()
            assertEquals(400, rest(HttpMethod.Post, "/v1/admin/catalog", t["alice"].token,
                AddManifestApp.newBuilder().setManifestUrl(thief.manifest("/m.json", "me.startupme.summary")).build()).status.value)
            thief.close()
        }
    }

    @Test
    fun `workspace apps stay in their workspace, developer apps in their owner's, until a server admin offers them`() = FakeApp().use { app ->
        orbitsTest(settings) {
            val t = team("alice", "bob", "carol")
            val carol = workspaceAdmin(t, "carol")
            val other = rest(HttpMethod.Post, "/v1/workspaces", t["alice"].token, CreateWorkspace.newBuilder().setName("other").build()).parse(Workspace.newBuilder()).build()
            rest(HttpMethod.Post, "/v1/invites/${invite(t["alice"].token, other.id)}/accept", carol.token).parse(Workspace.newBuilder())
            rest(HttpMethod.Put, "/v1/workspaces/${other.id}/members/${carol.user.id}/scopes", t["alice"].token,
                SetScopes.newBuilder().addScopes(Scopes.WORKSPACE_ADMIN).build()).parse(Ok.newBuilder())

            // a workspace app: added by carol for the team only
            val url = app.manifest("/tool/manifest.json", "me.startupme.tool", name = "Internal tool")
            val added = rest(HttpMethod.Post, "/v1/workspaces/${t.workspace.id}/catalog", carol.token, AddManifestApp.newBuilder().setManifestUrl(url).build())
                .parse(CatalogEntry.newBuilder())
            assertEquals(AppLevel.WORKSPACE, added.level)
            assertEquals(403, rest(HttpMethod.Post, "/v1/workspaces/${t.workspace.id}/catalog", t["bob"].token, AddManifestApp.newBuilder().setManifestUrl(url).build()).status.value)
            val creds = register(app.sign(url)).parse(RegisteredApp.newBuilder()).build()
            assertEquals(200, authorize(carol, creds.clientId, "${app.base}/callback", t.workspace.id).status.value)
            assertEquals(403, authorize(carol, creds.clientId, "${app.base}/callback", other.id).status.value) // not there
            assertEquals(400, rest(HttpMethod.Post, "/v1/workspaces/${other.id}/catalog", carol.token, AddManifestApp.newBuilder().setManifestUrl(url).build()).status.value)
            assertTrue(rest(HttpMethod.Get, "/v1/workspaces/${other.id}/catalog", carol.token).parse(Catalog.newBuilder()).entriesList.none { it.app.clientId == creds.clientId })

            // a developer app: bob registered it by hand; carol cannot install it, bob's own workspace admins could
            val dev = rest(HttpMethod.Post, "/v1/apps", t["bob"].token, CreateApp.newBuilder().setName("Bob's bot").addRedirectUris("https://bob.example/cb")
                .addScopes(Scopes.CHANNELS_CREATE).build()).parse(AppCreated.newBuilder()).build()
            assertEquals(403, authorize(carol, dev.app.clientId, "https://bob.example/cb", t.workspace.id).status.value)
            rest(HttpMethod.Post, "/v1/admin/catalog", t["alice"].token, AddManifestApp.newBuilder().setAppId(dev.app.id).build()).parse(CatalogEntry.newBuilder())
            assertEquals(200, authorize(carol, dev.app.clientId, "https://bob.example/cb", t.workspace.id).status.value) // offered now
            rest(HttpMethod.Delete, "/v1/admin/catalog/${dev.app.id}", t["alice"].token).parse(Ok.newBuilder())
            assertEquals(403, authorize(carol, dev.app.clientId, "https://bob.example/cb", t.workspace.id).status.value) // withdrawn
        }
    }

    @Test
    fun `with the verified policy, apps the global index verified register and install without an offer`() = FakeApp().use { app ->
        val verifiedUrl = app.manifest("/a/manifest.json", "me.startupme.ask", name = "Ask")
        val unverifiedUrl = app.manifest("/b/manifest.json", "com.example.unknown", name = "Unknown")
        fun listed(url: String, verified: Boolean) = """{"manifest_url":"$url","verified":$verified,"featured":$verified,"manifest":${app.pages[java.net.URI(url).path]}}"""
        app.pages["/catalog.json"] = """{"apps":[${listed(verifiedUrl, true)},${listed(unverifiedUrl, false)}]}"""
        orbitsTest(settings.copy(appPolicy = Marketplace.Policy.VERIFIED, marketplaceUrl = "${app.base}/catalog.json")) {
            val t = team("alice", "carol")
            val carol = workspaceAdmin(t, "carol")
            val catalog = rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/catalog", carol.token).parse(Catalog.newBuilder()).entriesList
            assertEquals(listOf("Ask"), catalog.filter { it.level == AppLevel.GLOBAL }.map { it.manifest.name }) // unverified ones are not offered
            assertTrue(catalog.single { it.manifest.name == "Ask" }.let { it.verified && it.featured && it.installable })

            assertEquals(403, register(app.sign(unverifiedUrl)).status.value)
            val creds = register(app.sign(verifiedUrl)).parse(RegisteredApp.newBuilder()).build()
            assertEquals(200, authorize(carol, creds.clientId, "${app.base}/callback", t.workspace.id).status.value)

            val admin = rest(HttpMethod.Get, "/v1/admin/marketplace", t["alice"].token).parse(Catalog.newBuilder()).entriesList
            assertEquals(setOf("Ask", "Unknown"), admin.map { it.manifest.name }.toSet())
            assertTrue(admin.none { it.offered })
        }
    }

    @Test
    fun `manifests must keep their URLs on their own origin`() = FakeApp().use { app ->
        orbitsTest(settings) {
            val t = team("alice")
            val bad = app.manifest("/x.json", "me.startupme.x", redirect = "https://elsewhere.example/cb")
            val r = rest(HttpMethod.Post, "/v1/admin/catalog", t["alice"].token, AddManifestApp.newBuilder().setManifestUrl(bad).build())
            assertEquals(400, r.status.value)
            assertTrue(r.bodyAsText().contains("origin"))
            assertEquals(400, rest(HttpMethod.Post, "/v1/admin/catalog", t["alice"].token,
                AddManifestApp.newBuilder().setManifestUrl(app.manifest("/y.json", "NotReverseDns")).build()).status.value)
        }
    }

    @Test
    fun `manifests on a private address are refused unless their host is trusted`() = FakeApp().use { app ->
        val url = app.manifest("/summary/manifest.json", "me.startupme.summary")
        val offer = AddManifestApp.newBuilder().setManifestUrl(url).build()
        orbitsTest(Settings()) {
            assertEquals(400, rest(HttpMethod.Post, "/v1/admin/catalog", team("alice").let { it["alice"].token }, offer).status.value)
        }
        orbitsTest(Settings(trustedHosts = setOf("127.0.0.1"))) {
            assertEquals(200, rest(HttpMethod.Post, "/v1/admin/catalog", team("alice").let { it["alice"].token }, offer).status.value)
        }
    }
}
