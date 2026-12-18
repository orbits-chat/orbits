package me.startupme.orbits

import io.ktor.http.HttpMethod
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.LinkPreview
import me.startupme.orbits.proto.v1.LinkPreviewRequest
import me.startupme.orbits.proto.v1.ServerFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LinkPreviewsTest {
    @Test
    fun `reads metadata without executing the page`() {
        val html = """<html><head><meta content='Ship &amp; share' property='og:title'><meta property='og:image' content='/cover.png'></head></html>"""
        assertEquals("Ship & share" to "/cover.png", previewMeta(html))
    }

    @Test
    fun `finds og tags after a large inline script, as on YouTube`() {
        val html = "<html><head><script>" + "var x = '<meta>';".repeat(60_000) + "</script>" +
            "<meta property=\"og:title\" content=\"Video\"><meta property=\"og:image\" content=\"https://i.ytimg.com/vi/x/maxresdefault.jpg\"></head>"
        assertEquals("Video" to "https://i.ytimg.com/vi/x/maxresdefault.jpg", previewMeta(html))
    }

    @Test
    fun `disallows URL credentials and non web ports`() {
        assertNull(previewUri("file:///etc/hosts"))
        assertNull(previewUri("https://me:secret@example.org/image"))
        assertNull(previewUri("http://example.org:8080/image"))
        assertEquals("https://example.org/image", previewUri("https://example.org/image#discard").toString())
    }

    @Test
    fun `preview endpoint requires membership and never fetches from encrypted conversations`() = orbitsTest(Settings(openSignup = true)) {
        val team = team("alice", "bob")
        val carol = signup("carol")
        suspend fun channel(name: String, encrypted: Boolean) = rest(HttpMethod.Post, "/v1/rpc", team["alice"].token,
            ClientFrame.newBuilder().setReqId(1L).setCreateConversation(CreateConversation.newBuilder().setName(name)
                .setWorkspaceId(team.workspace.id).setKind(Conversation.Kind.CHANNEL).setE2Ee(encrypted)).build())
            .parse(ServerFrame.newBuilder()).conversations.getConversations(0)
        val req = LinkPreviewRequest.newBuilder().setConversationId(channel("encrypted", true).id).setUrl("https://example.org/").build()
        assertEquals(401, rest(HttpMethod.Post, "/v1/link-preview", body = req).status.value)
        assertEquals(403, rest(HttpMethod.Post, "/v1/link-preview", team["alice"].token, req).status.value)
        assertEquals(404, rest(HttpMethod.Post, "/v1/link-preview", carol.token, req).status.value)
        val plain = channel("plain", false)
        val loopback = req.toBuilder().setConversationId(plain.id).setUrl("http://127.0.0.1/").build()
        assertEquals(LinkPreview.getDefaultInstance(),
            rest(HttpMethod.Post, "/v1/link-preview", team["alice"].token, loopback).parse(LinkPreview.newBuilder()).build())
    }
}
