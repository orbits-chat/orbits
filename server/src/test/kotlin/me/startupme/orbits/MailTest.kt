package me.startupme.orbits

import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.GreenMailUtil
import com.icegreen.greenmail.util.ServerSetupTest
import com.google.protobuf.StringValue
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.server.testing.ApplicationTestBuilder
import jakarta.mail.internet.MimeMessage
import me.startupme.orbits.proto.v1.AuthResult
import me.startupme.orbits.proto.v1.ChangePassword
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.CreateInvite
import me.startupme.orbits.proto.v1.CreateWorkspace
import me.startupme.orbits.proto.v1.Workspace
import me.startupme.orbits.proto.v1.Workspaces
import me.startupme.orbits.proto.v1.Invite
import me.startupme.orbits.proto.v1.LoginRequest
import me.startupme.orbits.proto.v1.Me
import me.startupme.orbits.proto.v1.MessagePosted
import me.startupme.orbits.proto.v1.NotificationSettings
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.PasswordResetConfirm
import me.startupme.orbits.proto.v1.PasswordResetRequest
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.UpdateNotificationSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** P1 step 4: verification, password reset, security notices and the digest over SMTP (GreenMail). */
class MailTest {
    private fun withMail(digestDelayMinutes: Long = 60, block: suspend ApplicationTestBuilder.(GreenMail) -> Unit) {
        val green = GreenMail(ServerSetupTest.SMTP.dynamicPort()).apply { start() }
        try {
            val mail = MailSettings(from = "orbits <orbits@example.com>",
                primary = TransportConfig("smtp", smtp = SmtpConfig(host = "127.0.0.1", port = green.smtp.port, security = "none")))
            orbitsTest(Settings(mail = mail, publicUrl = "http://orbits.test", digestDelayMinutes = digestDelayMinutes)) { block(green) }
        } finally {
            green.stop()
        }
    }

    /** Mails to [to] received so far, after queued sends finished. */
    private suspend fun mails(green: GreenMail, to: String): List<MimeMessage> {
        currentServices!!.mailer.drain()
        return green.receivedMessages.filter { m -> m.allRecipients.any { it.toString() == to } }
    }

    /** The text/plain alternative (the HTML one is quoted-printable and harder to read). */
    private fun text(m: MimeMessage) = ((m.content as jakarta.mail.internet.MimeMultipart).getBodyPart(0).content as String)
    private fun html(m: MimeMessage) = ((m.content as jakarta.mail.internet.MimeMultipart).getBodyPart(1).content as String)

    private fun token(m: MimeMessage) = Regex("token=([A-Za-z0-9_-]+)").find(text(m))!!.groupValues[1]

    private suspend fun ApplicationTestBuilder.verify(green: GreenMail, who: AuthResult, email: String) {
        val link = mails(green, email).single { it.subject.contains("Verify") }
        assertTrue(text(link).contains("http://orbits.test/v1/auth/verify-email?token="))
        assertEquals(200, client.get("/v1/auth/verify-email?token=${token(link)}").status.value)
        assertTrue(rest(HttpMethod.Get, "/v1/me", who.token).parse(Me.newBuilder()).emailVerified)
    }

    @Test
    fun `workspace creation waits for verification and the original grant resumes exactly once`() = withMail { green ->
        val user = signup("alice")
        rest(HttpMethod.Put, "/v1/admin/server-policy", user.token, me.startupme.orbits.proto.v1.ServerPolicy.newBuilder().setPublicServer(true).build())
        val base = "/v1/workspace-onboarding/"
        val draft = me.startupme.orbits.proto.v1.CreateWorkspace.newBuilder().setName("Team").build()
        val grant = rest(HttpMethod.Post, base + "grant", user.token).parse(com.google.protobuf.StringValue.newBuilder()).value
        assertEquals(403, rest(HttpMethod.Post, "/v1/workspaces", user.token, draft).status.value)
        assertEquals(403, rest(HttpMethod.Post, base + "complete", grant, draft).status.value)
        assertEquals(401, rest(HttpMethod.Post, base + "email-send", user.token).status.value)
        assertEquals(200, rest(HttpMethod.Post, base + "email-send", grant).status.value)
        assertEquals(429, rest(HttpMethod.Post, base + "email-send", grant).status.value)
        val code = Regex("""\b[0-9]{6}\b""").find(text(mails(green, "alice@example.com").last { it.subject.contains("code") }))!!.value
        suspend fun confirm(value: String) = rest(HttpMethod.Post, base + "email-confirm", grant, com.google.protobuf.StringValue.of(value)).parse(com.google.protobuf.BoolValue.newBuilder()).value
        val wrong = if (code == "000000") "999999" else "000000"
        repeat(5) { assertFalse(confirm(wrong)) }
        assertFalse(confirm(code), "a locked code cannot be used even if correct")
        suspend fun ageCode() = currentServices!!.outbox.db.tx { it.execute("update workspace_email_codes set sent_at=? where user_id=?", now() - 601_000, user.user.id) }
        ageCode()
        assertEquals(200, rest(HttpMethod.Post, base + "email-send", grant).status.value)
        val replacement = Regex("""\b[0-9]{6}\b""").find(text(mails(green, "alice@example.com").last { it.subject.contains("code") }))!!.value
        ageCode()
        assertFalse(confirm(replacement), "an expired code cannot verify an account")
        assertEquals(200, rest(HttpMethod.Post, base + "email-send", grant).status.value)
        val fresh = Regex("""\b[0-9]{6}\b""").find(text(mails(green, "alice@example.com").last { it.subject.contains("code") }))!!.value
        assertTrue(confirm(fresh))
        assertTrue(rest(HttpMethod.Get, "/v1/me", user.token).parse(Me.newBuilder()).emailVerified)
        val first = rest(HttpMethod.Post, base + "complete", grant, draft).parse(me.startupme.orbits.proto.v1.Workspace.newBuilder()).id
        assertEquals(first, rest(HttpMethod.Post, base + "complete", grant, draft).parse(me.startupme.orbits.proto.v1.Workspace.newBuilder()).id)
    }

    @Test
    fun `signup mails a verification link that works once`() = withMail { green ->
        val alice = signup("alice")
        assertFalse(rest(HttpMethod.Get, "/v1/me", alice.token).parse(Me.newBuilder()).emailVerified)
        val link = mails(green, "alice@example.com").single()
        assertEquals("Verify your email for orbits", link.subject)
        assertTrue(html(link).contains(">Verify email</a>")) // the HTML alternative uses the default template
        val t = token(link)
        assertTrue(client.get("/v1/auth/verify-email?token=$t").bodyAsText().contains("verified"))
        assertTrue(rest(HttpMethod.Get, "/v1/me", alice.token).parse(Me.newBuilder()).emailVerified)
        assertEquals(400, client.get("/v1/auth/verify-email?token=$t").status.value) // single use
        assertEquals(400, rest(HttpMethod.Post, "/v1/me/email/verification", alice.token).status.value) // nothing left to verify
    }

    @Test
    fun `invites can be mailed, and the mailed link signs people up`() = withMail { green ->
        val t = team("admin", "bob")
        val ws = t.workspace.id
        suspend fun create(token: String, emails: List<String>) =
            rest(HttpMethod.Post, "/v1/workspaces/$ws/invites", token, CreateInvite.newBuilder().setMaxUses(2).addAllEmails(emails).build())
        val invite = create(t["admin"].token, listOf(" New@Example.com ", "new@example.com", "carol@example.com")).parse(Invite.newBuilder()).build()

        val mail = mails(green, "new@example.com").single() // the same address twice is mailed once
        assertEquals("admin invited you to team on orbits", mail.subject)
        assertTrue(text(mail).contains("http://orbits.test/?invite=${invite.code}"))
        assertTrue(html(mail).contains(">Accept the invite</a>"))
        assertEquals(1, mails(green, "carol@example.com").size)
        assertEquals(200, signupRaw("newbie", invite.code, email = "new@example.com").status.value)

        assertEquals(400, create(t["admin"].token, listOf("not-an-email")).status.value)
        assertEquals(400, create(t["admin"].token, (1..21).map { "p$it@example.com" }).status.value)
        assertEquals(403, create(t["bob"].token, listOf("x@example.com")).status.value) // members:invite still applies
        assertTrue(mails(green, "x@example.com").isEmpty())
    }

    @Test
    fun `onboarding creates the workspace and mails initial invites exactly once`() = withMail { green ->
        val owner = signup("owner")
        val grant = rest(HttpMethod.Post, "/v1/workspace-onboarding/grant", owner.token).parse(StringValue.newBuilder()).value
        val draft = CreateWorkspace.newBuilder().setName("Design").addAllInviteEmails(listOf(" New@Example.com ", "new@example.com"))
        val path = "/v1/workspace-onboarding/complete"
        assertEquals(400, rest(HttpMethod.Post, path, grant, draft.clone().addInviteEmails("invalid").build()).status.value)
        assertEquals(0, rest(HttpMethod.Get, "/v1/workspaces", owner.token).parse(Workspaces.newBuilder()).workspacesCount)
        val created = rest(HttpMethod.Post, path, grant, draft.build()).parse(Workspace.newBuilder())
        assertEquals(created.id, rest(HttpMethod.Post, path, grant, draft.build()).parse(Workspace.newBuilder()).id)
        assertFalse(created.listed)
        val mail = mails(green, "new@example.com").single()
        val invite = Regex("invite=([A-Za-z0-9_-]+)").find(text(mail))!!.groupValues[1]
        val member = signupRaw("newbie", invite, email = "new@example.com").parse(AuthResult.newBuilder())
        val joined = rest(HttpMethod.Get, "/v1/workspaces", member.token).parse(Workspaces.newBuilder()).workspacesList.single()
        assertEquals(created.id, joined.id)
    }

    @Test
    fun `password reset by mail signs every device out and reveals no accounts`() = withMail { green ->
        val alice = signup("alice")
        rest(HttpMethod.Post, "/v1/auth/password-reset", body = PasswordResetRequest.newBuilder().setEmail("nobody@example.com").build()).parse(Ok.newBuilder())
        assertTrue(mails(green, "nobody@example.com").isEmpty())

        rest(HttpMethod.Post, "/v1/auth/password-reset", body = PasswordResetRequest.newBuilder().setEmail("ALICE@example.com").build()).parse(Ok.newBuilder())
        val mail = mails(green, "alice@example.com").single { it.subject.contains("Reset") }
        assertTrue(text(mail).contains("http://orbits.test/reset-password?token="))
        assertEquals(200, client.get("/reset-password?token=x").status.value)

        val t = token(mail)
        rest(HttpMethod.Post, "/v1/auth/password-reset/confirm", body = PasswordResetConfirm.newBuilder().setToken(t).setNewPassword("brand-new-pass").build()).parse(Ok.newBuilder())
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", alice.token).status.value)
        assertEquals(400, rest(HttpMethod.Post, "/v1/auth/password-reset/confirm", body = PasswordResetConfirm.newBuilder().setToken(t).setNewPassword("another-pass").build()).status.value)
        val again = rest(HttpMethod.Post, "/v1/auth/login", body = LoginRequest.newBuilder().setHandle("alice").setPassword("brand-new-pass").build()).parse(AuthResult.newBuilder()).build()
        assertTrue(rest(HttpMethod.Get, "/v1/me", again.token).parse(Me.newBuilder()).emailVerified) // the link proved the address
    }

    @Test
    fun `security notices go to verified addresses`() = withMail { green ->
        val alice = signup("alice")
        rest(HttpMethod.Post, "/v1/auth/login", body = LoginRequest.newBuilder().setHandle("alice").setPassword(PASSWORD).setDeviceName("phone").build()).parse(AuthResult.newBuilder())
        assertTrue(mails(green, "alice@example.com").none { it.subject.contains("sign-in") }) // not verified yet
        verify(green, alice, "alice@example.com")

        rest(HttpMethod.Post, "/v1/auth/login", body = LoginRequest.newBuilder().setHandle("alice").setPassword(PASSWORD).setDeviceName("laptop").build()).parse(AuthResult.newBuilder())
        val signIn = mails(green, "alice@example.com").single { it.subject.contains("sign-in") }
        assertTrue(text(signIn).contains("laptop"))
        assertTrue(html(signIn).contains("<b>laptop</b>"))

        rest(HttpMethod.Put, "/v1/me/password", alice.token, ChangePassword.newBuilder().setCurrentPassword(PASSWORD).setNewPassword("changed-pass-1").build()).parse(Ok.newBuilder())
        assertEquals(1, mails(green, "alice@example.com").count { it.subject.contains("password was changed") })
    }

    @Test
    fun `the digest lists unread DMs and mentions once, without content`() = withMail(digestDelayMinutes = 0) { green ->
        val t = team("alice", "bob")
        val (alice, bob) = t["alice"] to t["bob"]
        verify(green, bob, "bob@example.com")
        rest(HttpMethod.Put, "/v1/notification-settings", bob.token, UpdateNotificationSettings.newBuilder().setEmailDigest(true).build()).parse(NotificationSettings.newBuilder())

        val dm = rest(HttpMethod.Post, "/v1/rpc", alice.token, ClientFrame.newBuilder().setReqId(1).setCreateConversation(CreateConversation.newBuilder()
            .setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.DM).addMemberIds(bob.user.id)).build()).parse(ServerFrame.newBuilder()).conversations.getConversations(0).id
        for (text in listOf("the secret is 42", "and another")) {
            rest(HttpMethod.Post, "/v1/rpc", alice.token, ClientFrame.newBuilder().setReqId(2).setSend(Send.newBuilder().setConversationId(dm)
                .setClientMsgId(System.nanoTime()).setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText(text))))).build())
                .parse(ServerFrame.newBuilder())
        }
        Thread.sleep(5)
        currentServices!!.mail.digest()
        val digest = mails(green, "bob@example.com").single { it.subject.contains("unread") }
        val body = text(digest)
        assertTrue(body.contains("2 new messages in a direct message"), body)
        assertFalse(body.contains("secret"))

        currentServices!!.mail.digest()
        assertEquals(1, mails(green, "bob@example.com").count { it.subject.contains("unread") }) // nothing new since
    }

    @Test
    fun `without SMTP mail features are off`() = orbitsTest {
        val alice = signup("alice")
        assertEquals(400, rest(HttpMethod.Post, "/v1/auth/password-reset", body = PasswordResetRequest.newBuilder().setEmail("alice@example.com").build()).status.value)
        assertEquals(400, rest(HttpMethod.Post, "/v1/me/email/verification", alice.token).status.value)
    }
}
