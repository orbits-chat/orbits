package me.startupme.orbits

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MailTemplateTest {
    private fun render(t: String, ctx: Map<String, Any?>, html: Boolean = true) = Mustache.render(Mustache.parse(t), ctx, html)

    @Test
    fun `variables, escaping, sections and standalone lines`() {
        assertEquals("Hi &lt;b&gt;bob&lt;/b&gt;", render("Hi {{name}}", mapOf("name" to "<b>bob</b>")))
        assertEquals("Hi <b>bob</b>", render("Hi {{{name}}}", mapOf("name" to "<b>bob</b>")))
        assertEquals("Hi <b>", render("Hi {{name}}", mapOf("name" to "<b>"), html = false)) // text mail is not escaped
        assertEquals("[a][b]", render("{{#xs}}[{{.}}]{{/xs}}", mapOf("xs" to listOf("a", "b"))))
        assertEquals("logo", render("{{#logo}}logo{{/logo}}{{^logo}}name{{/logo}}", mapOf("logo" to "x.png")))
        assertEquals("name", render("{{#logo}}logo{{/logo}}{{^logo}}name{{/logo}}", mapOf("logo" to "")))
        assertEquals("start\n• a\n• b\nend", render("start\n{{#xs}}\n• {{.}}\n{{/xs}}\nend", mapOf("xs" to listOf("a", "b")), html = false))
        assertEquals("", render("{{! a comment }}", emptyMap()))
        assertFailsWith<IllegalArgumentException> { Mustache.parse("{{#a}}x") }
        assertFailsWith<IllegalArgumentException> { Mustache.parse("{{#a}}x{{/b}}") }
        assertFailsWith<IllegalArgumentException> { Mustache.parse("{{name") }
    }

    private val globals = mapOf("product_name" to "Acme Chat", "public_url" to "https://chat.acme.test", "logo_url" to "", "brand_color" to "#123456")

    @Test
    fun `built-in templates render with layout, branding and escaping`() {
        val t = MailTemplates(null, globals)
        val r = t.render(MailTemplates.Kind.NEW_SIGN_IN, mapOf("handle" to "eve<script>", "device" to "Phone", "time" to "now"))
        assertEquals("New sign-in to your Acme Chat account", r.subject)
        assertTrue(r.html.contains("@eve&lt;script&gt;"))
        assertFalse(r.html.contains("<script>"))
        assertTrue(r.html.contains("color:#123456")) // brand color, and the product name instead of a logo
        assertTrue(r.text.contains("@eve<script>") && r.text.contains("Acme Chat · https://chat.acme.test"))
        val digest = t.render(MailTemplates.Kind.DIGEST, mapOf("items" to listOf("2 new messages in #ops")))
        assertTrue(digest.html.contains("<li>2 new messages in #ops</li>"))
        assertTrue(digest.text.contains("• 2 new messages in #ops"))
    }

    @Test
    fun `custom templates override file by file and broken ones stop the server`() {
        val dir = Files.createTempDirectory("mail-templates").toFile()
        dir.resolve("verify_email.subject.txt").writeText("Welcome to {{product_name}}! Please confirm")
        dir.resolve("layout.html").writeText("<div class=brand>{{{content}}}</div>")
        val t = MailTemplates(dir.path, globals)
        val r = t.render(MailTemplates.Kind.VERIFY_EMAIL, mapOf("link" to "https://x/?token=1", "hours" to 24))
        assertEquals("Welcome to Acme Chat! Please confirm", r.subject)
        assertTrue(r.html.startsWith("<div class=brand>"))
        assertTrue(r.text.contains("https://x/?token=1")) // text body and layout still the defaults

        dir.resolve("digest.html").writeText("{{#items}}<li>{{.}}</li>") // never closed
        val e = assertFailsWith<IllegalStateException> { MailTemplates(dir.path, globals) }
        assertTrue(e.message!!.contains("digest.html"))
    }
}
