package me.startupme.orbits

import java.security.KeyPair
import java.security.Signature
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** RFC 8291 section 5 / appendix A test vector, VAPID signature, and curve checks. Also a reference for client authors. */
class WebPushCryptoTest {
    private fun b64(s: String) = Base64.getUrlDecoder().decode(s.filterNot { it.isWhitespace() })

    private val uaPublic = b64("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcx aOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4")
    private val uaPrivate = b64("q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94")
    private val asPublic = b64("BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIg Dll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8")
    private val asPrivate = b64("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw")
    private val auth = b64("BTBZMqHH6r4Tts7J_aSIgg")
    private val salt = b64("DGv6ra1nlYgDCS1FRnbzlw")
    private val expected = b64("""
        DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27ml
        mlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPT
        pK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN""")
    private val plaintext = "When I grow up, I want to be a watermelon".toByteArray()

    @Test
    fun `encryption matches RFC 8291 byte for byte`() {
        val sender = KeyPair(P256.publicKey(asPublic), P256.privateKey(asPrivate))
        assertContentEquals(expected, WebPushCrypto.encrypt(plaintext, uaPublic, auth, sender, salt))
    }

    @Test
    fun `decryption of the RFC message and a random round trip`() {
        assertContentEquals(plaintext, WebPushCrypto.decrypt(expected, uaPrivate, uaPublic, auth))
        val device = P256.generate()
        val devicePublic = P256.raw(device.public as java.security.interfaces.ECPublicKey)
        val body = WebPushCrypto.encrypt("안녕 🔔".toByteArray(), devicePublic, auth)
        assertEquals("안녕 🔔", WebPushCrypto.decrypt(body, P256.raw(device.private as java.security.interfaces.ECPrivateKey), devicePublic, auth).decodeToString())
    }

    @Test
    fun `points off the curve are refused`() {
        assertFailsWith<IllegalArgumentException> { P256.publicKey(byteArrayOf(4) + ByteArray(64) { it.toByte() }) }
        assertFailsWith<IllegalArgumentException> { P256.publicKey(ByteArray(65)) }
        P256.publicKey(uaPublic)
    }

    @Test
    fun `VAPID JWT verifies with the advertised key`() {
        val vapid = Vapid(P256.generate(), "mailto:admin@example.com")
        val header = vapid.authorization("https://push.example.net/push/abc")
        val token = header.substringAfter("t=").substringBefore(",")
        val (h, c, s) = token.split('.')
        assertTrue(Base64.getUrlDecoder().decode(c).decodeToString().contains("\"aud\":\"https://push.example.net\""))
        assertContentEquals(vapid.publicKey, Base64.getUrlDecoder().decode(header.substringAfter("k=")))
        val ok = Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initVerify(P256.publicKey(vapid.publicKey)); update("$h.$c".toByteArray()); verify(Base64.getUrlDecoder().decode(s))
        }
        assertTrue(ok)
    }
}
