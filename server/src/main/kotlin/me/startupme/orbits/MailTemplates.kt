package me.startupme.orbits

import java.io.File

/**
 * A small Mustache subset for mail templates: {{var}} (HTML-escaped in HTML templates), {{{var}}} (raw),
 * {{#name}}...{{/name}} (repeat per list item with {{.}}, or once if non-empty), {{^name}}...{{/name}} (if empty),
 * {{! comment}}. Section tags alone on a line take the line with them.
 */
object Mustache {
    sealed interface Node
    private data class Text(val s: String) : Node
    private data class Var(val name: String, val escape: Boolean) : Node
    private data class Section(val name: String, val inverted: Boolean, val children: List<Node>) : Node

    private val standalone = Regex("""(?m)^[ \t]*(\{\{[#^/!][^}]*}})[ \t]*\r?\n""")

    fun parse(template: String): List<Node> {
        val src = standalone.replace(template) { it.groupValues[1] }
        val stack = ArrayDeque<Pair<String, MutableList<Node>>>().apply { addLast("" to mutableListOf()) }
        val sections = ArrayDeque<Pair<String, Boolean>>()
        var i = 0
        while (i < src.length) {
            val open = src.indexOf("{{", i)
            if (open < 0) { stack.last().second += Text(src.substring(i)); break }
            if (open > i) stack.last().second += Text(src.substring(i, open))
            if (src.startsWith("{{{", open)) {
                val close = src.indexOf("}}}", open).takeIf { it >= 0 } ?: throw IllegalArgumentException("unclosed {{{ at $open")
                stack.last().second += Var(src.substring(open + 3, close).trim(), escape = false)
                i = close + 3
                continue
            }
            val close = src.indexOf("}}", open).takeIf { it >= 0 } ?: throw IllegalArgumentException("unclosed {{ at $open")
            val tag = src.substring(open + 2, close).trim()
            i = close + 2
            when {
                tag.startsWith("!") -> {}
                tag.startsWith("#") || tag.startsWith("^") -> {
                    sections.addLast(tag.substring(1).trim() to tag.startsWith("^"))
                    stack.addLast(tag.substring(1).trim() to mutableListOf())
                }
                tag.startsWith("/") -> {
                    val name = tag.substring(1).trim()
                    val (openName, inverted) = sections.removeLastOrNull() ?: throw IllegalArgumentException("{{/$name}} without an opening tag")
                    if (openName != name) throw IllegalArgumentException("{{/$name}} closes {{#$openName}}")
                    val (_, children) = stack.removeLast()
                    stack.last().second += Section(name, inverted, children)
                }
                tag.isEmpty() -> throw IllegalArgumentException("empty tag at $open")
                else -> stack.last().second += Var(tag, escape = true)
            }
        }
        if (sections.isNotEmpty()) throw IllegalArgumentException("{{#${sections.last().first}}} is never closed")
        return stack.single().second
    }

    fun render(nodes: List<Node>, ctx: Map<String, Any?>, html: Boolean): String = buildString { render(nodes, ctx, html, this) }

    private fun render(nodes: List<Node>, ctx: Map<String, Any?>, html: Boolean, out: StringBuilder) {
        for (n in nodes) when (n) {
            is Text -> out.append(n.s)
            is Var -> {
                val v = ctx[n.name]?.toString() ?: ""
                out.append(if (html && n.escape) escape(v) else v)
            }
            is Section -> {
                val v = ctx[n.name]
                val truthy = when (v) { null -> false; is Boolean -> v; is Collection<*> -> v.isNotEmpty(); is String -> v.isNotEmpty(); else -> true }
                when {
                    n.inverted -> if (!truthy) render(n.children, ctx, html, out)
                    v is Collection<*> -> v.forEach { item -> render(n.children, ctx + (if (item is Map<*, *>) item.mapKeys { it.key.toString() } else mapOf("." to item)), html, out) }
                    truthy -> render(n.children, ctx, html, out)
                }
            }
        }
    }

    fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
}

/**
 * Mail templates: per kind a subject, a text and an HTML body, wrapped in layout.txt / layout.html. Defaults ship in
 * the server (resources/mail); a file of the same name in [dir] replaces one default. Every template is parsed and
 * rendered with sample values at startup, so a broken custom template stops the server instead of a mail.
 */
class MailTemplates(private val dir: String?, private val globals: Map<String, String>) {
    enum class Kind(val id: String, val sample: Map<String, Any>) {
        VERIFY_EMAIL("verify_email", mapOf("link" to "https://example.com/v?token=t", "hours" to 24)),
        WORKSPACE_CODE("workspace_code", mapOf("code" to "123456")),
        PASSWORD_RESET("password_reset", mapOf("link" to "https://example.com/r?token=t", "handle" to "alice")),
        PASSWORD_RESET_DONE("password_reset_done", emptyMap()),
        NEW_SIGN_IN("new_sign_in", mapOf("handle" to "alice", "device" to "Firefox on Linux", "time" to "2026-01-01 09:00 UTC")),
        PASSWORD_CHANGED("password_changed", emptyMap()),
        PASSWORD_RESET_BY_ADMIN("password_reset_by_admin", emptyMap()),
        DIGEST("digest", mapOf("items" to listOf("2 new messages in a direct message", "1 mention in #general"))),
        INVITE("invite", mapOf("link" to "https://example.com/?invite=c", "workspace" to "Acme", "inviter" to "Minji Kim", "expires" to "2026-01-08")),
    }

    class Rendered(val subject: String, val text: String, val html: String)

    private class Language(val layoutText: List<Mustache.Node>, val layoutHtml: List<Mustache.Node>, val parts: Map<Kind, Triple<List<Mustache.Node>, List<Mustache.Node>, List<Mustache.Node>>>)

    private val languages = I18n.SUPPORTED.associateWith { locale ->
        Language(load("layout.txt", locale), load("layout.html", locale),
            Kind.entries.associateWith { k -> Triple(load("${k.id}.subject.txt", locale), load("${k.id}.txt", locale), load("${k.id}.html", locale)) })
    }

    init {
        for (locale in I18n.SUPPORTED) Kind.entries.forEach { render(it, it.sample, locale) } // fail fast on templates that cannot render
    }

    /** In [locale], falling back to English for a template nobody translated. */
    fun render(kind: Kind, vars: Map<String, Any>, locale: String = I18n.defaultLocale): Rendered {
        val language = languages[locale] ?: languages.getValue("en")
        val ctx: Map<String, Any?> = globals + vars + ("lang" to locale)
        val layoutText = language.layoutText
        val layoutHtml = language.layoutHtml
        val (subject, text, html) = language.parts.getValue(kind)
        val s = Mustache.render(subject, ctx, html = false).lines().joinToString(" ") { it.trim() }.trim()
        val withSubject = ctx + ("subject" to s)
        return Rendered(
            subject = s,
            text = Mustache.render(layoutText, withSubject + ("content" to Mustache.render(text, ctx, html = false).trim()), html = false).trim() + "\n",
            html = Mustache.render(layoutHtml, withSubject + ("content" to Mustache.render(html, ctx, html = true)), html = true),
        )
    }

    /**
     * Overrides are per language: ORBITS_MAIL_TEMPLATES_DIR/<locale>/<name>, and for English also .../<name>. Then the
     * built-in translation, then the built-in English.
     */
    private fun load(name: String, locale: String): List<Mustache.Node> {
        val custom = dir?.let { d -> listOfNotNull(File(d, "$locale/$name"), if (locale == "en") File(d, name) else null).firstOrNull { it.isFile } }
        val text = custom?.readText()
            ?: (if (locale == "en") null else MailTemplates::class.java.getResource("/mail/$locale/$name")?.readText())
            ?: MailTemplates::class.java.getResource("/mail/$name")?.readText()
            ?: throw IllegalStateException("mail template $name is missing")
        return try {
            Mustache.parse(text)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException("mail template ${custom?.path ?: name}: ${e.message}")
        }
    }
}
