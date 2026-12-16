package me.startupme.orbits

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import me.startupme.orbits.proto.v1.Me
import me.startupme.orbits.proto.v1.UpdateMe
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class I18nTest {
    /** Every source text the web pages and the server use (same rules as the pages' t() calls and data-i18n markup). */
    private fun sourceTexts(): Set<String> {
        val res = File("src/main/resources")
        val js = { s: String -> s.replace("\\'", "'").replace("\\\"", "\"") }
        val out = linkedSetOf<String>()
        for (f in listOf("admin/admin.js", "oauth/authorize.html", "pages/reset-password.html", "i18n/i18n.js")) {
            val s = File(res, f).readText()
            Regex("""\bt\(\s*'((?:[^'\\]|\\.)*)'""").findAll(s).forEach { out += js(it.groupValues[1]) }
            Regex("""\bt\(\s*"((?:[^"\\]|\\.)*)"""").findAll(s).forEach { out += js(it.groupValues[1]) }
            Regex("""card\('((?:[^'\\]|\\.)*)'""").findAll(s).forEach { out += js(it.groupValues[1]) }
        }
        for (f in listOf("admin/index.html", "oauth/authorize.html", "pages/reset-password.html")) {
            val s = File(res, f).readText()
            Regex("""<(\w+)[^>]*\bdata-i18n\b[^>]*>([^<]*)</\1>""").findAll(s).forEach { out += it.groupValues[2].trim() }
            Regex("""placeholder="([^"]*)"""").findAll(s).forEach { out += it.groupValues[1] }
        }
        File("src/main/kotlin/me/startupme/orbits").listFiles()!!.forEach { f ->
            val s = f.readText()
            Regex("""I18n\.t\([^,]+,\s*"((?:[^"\\]|\\.)*)"""").findAll(s).forEach { out += it.groupValues[1] }
            Regex("""line\(\w+(?:\.\w+\(\))?,\s*"([^"]+)",\s*"([^"]+)"""").findAll(s).forEach { out += it.groupValues[1]; out += it.groupValues[2] }
            Regex("""account\([^"]*"([^"]+)",\s*"([^"]+)"""").findAll(s).forEach { out += it.groupValues[1]; out += it.groupValues[2] }
            Regex("""if \(ok\) "([^"]+)" else "([^"]+)"""").findAll(s).forEach { out += it.groupValues[1]; out += it.groupValues[2] }
        }
        return out - ""
    }

    @Test
    fun `every language translates every text, with the same placeholders`() {
        val texts = sourceTexts()
        assertTrue(texts.size > 150, "found only ${texts.size} texts; did the extraction break?")
        val placeholders = { s: String -> Regex("""\{(\w+)}""").findAll(s).map { it.groupValues[1] }.toSet() }
        for (locale in I18n.SUPPORTED - "en") {
            val catalog = I18n.catalog(locale)
            assertEquals(emptyList(), texts.filter { it !in catalog }, "$locale is missing translations")
            assertEquals(emptyList(), catalog.keys.filter { it !in texts }, "$locale has texts nothing uses")
            assertEquals(emptyList(), catalog.filter { (k, v) -> placeholders(k) != placeholders(v) }.keys.toList(), "$locale placeholders differ")
        }
    }

    @Test
    fun `languages come from tags and Accept-Language`() {
        assertEquals("de", I18n.fromAcceptLanguage("de-DE,de;q=0.9,en;q=0.8"))
        assertEquals("ja", I18n.fromAcceptLanguage("fr-CH, fr;q=0.9, ja;q=0.5"))
        assertEquals("en", I18n.fromAcceptLanguage("ko;q=0.2, en"))
        assertNull(I18n.fromAcceptLanguage("fr"))
        assertEquals("ko", I18n.localeOf("ko_KR"))
        assertEquals("en", I18n.localeOf("pt-BR"))
        assertEquals("#dev에 추가됨", I18n.t("ko", "Added to #{channel}", "channel" to "dev"))
    }

    @Test
    fun `mail renders in every language`() {
        val templates = MailTemplates(null, mapOf("product_name" to "orbits", "public_url" to "https://orbits.test", "logo_url" to "", "brand_color" to "#000"))
        val vars = MailTemplates.Kind.VERIFY_EMAIL.sample
        assertEquals("Verify your email for orbits", templates.render(MailTemplates.Kind.VERIFY_EMAIL, vars, "en").subject)
        assertEquals("orbits 이메일 인증", templates.render(MailTemplates.Kind.VERIFY_EMAIL, vars, "ko").subject)
        assertTrue(templates.render(MailTemplates.Kind.VERIFY_EMAIL, vars, "ja").html.contains("<html lang=\"ja\">"))
        assertTrue(templates.render(MailTemplates.Kind.PASSWORD_RESET, MailTemplates.Kind.PASSWORD_RESET.sample, "de").text.contains("Der Link gilt eine Stunde"))
    }

    @Test
    fun `accounts carry a language, from signup or later`() = orbitsTest {
        val first = client.post("/v1/auth/signup") {
            header(HttpHeaders.AcceptLanguage, "ja-JP,ja;q=0.9")
            contentType(ContentType.Application.Json)
            setBody("""{"handle":"aiko","password":"$PASSWORD","email":"aiko@example.com"}""")
        }
        val token = Regex("\"token\":\\s*\"([^\"]+)\"").find(first.bodyAsText())!!.groupValues[1]
        assertEquals("ja", rest(HttpMethod.Get, "/v1/me", token).parse(Me.newBuilder()).locale)
        assertEquals("de", rest(HttpMethod.Put, "/v1/me", token, UpdateMe.newBuilder().setLocale("de-AT").build()).parse(Me.newBuilder()).locale)
        assertEquals(400, rest(HttpMethod.Put, "/v1/me", token, UpdateMe.newBuilder().setLocale("xx").build()).status.value)
        assertEquals("en", rest(HttpMethod.Put, "/v1/me", token, UpdateMe.newBuilder().setLocale("").build()).parse(Me.newBuilder()).locale) // server default
        assertTrue(client.get("/i18n/ko.json").bodyAsText().contains("\"Sign in\": \"로그인\""))
        assertTrue(client.get("/v1/auth/verify-email?token=nope") { header(HttpHeaders.AcceptLanguage, "ko") }.bodyAsText().contains("잘못되었거나 만료된 링크입니다."))
    }
}
