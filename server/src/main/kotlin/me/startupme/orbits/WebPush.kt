package me.startupme.orbits

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** P-256 keys in the raw forms Web Push uses: 65-byte uncompressed points and 32-byte private scalars. */
object P256 {
    val params: ECParameterSpec = AlgorithmParameters.getInstance("EC")
        .apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
    private val p = BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
    private val b = BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16)

    /** Decodes an uncompressed point, refusing anything that is not on the curve (invalid-curve attacks). */
    fun publicKey(raw: ByteArray): ECPublicKey {
        require(raw.size == 65 && raw[0] == 4.toByte()) { "not an uncompressed P-256 point" }
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        require(x < p && y < p && y.modPow(BigInteger.TWO, p) == x.pow(3).subtract(x.multiply(BigInteger.valueOf(3))).add(b).mod(p)) { "point is not on P-256" }
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params)) as ECPublicKey
    }

    fun privateKey(raw: ByteArray): ECPrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger(1, raw), params)) as ECPrivateKey

    fun raw(key: ECPublicKey): ByteArray = byteArrayOf(4) + fixed(key.w.affineX) + fixed(key.w.affineY)
    fun raw(key: ECPrivateKey): ByteArray = fixed(key.s)

    fun generate(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun fixed(n: BigInteger): ByteArray {
        val bytes = n.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        return ByteArray(32 - bytes.size) + bytes
    }
}

/** RFC 8291 message encryption with the RFC 8188 "aes128gcm" content coding: one record, rs 4096. */
object WebPushCrypto {
    private val random = SecureRandom()

    fun encrypt(plaintext: ByteArray, uaPublic: ByteArray, authSecret: ByteArray,
                sender: KeyPair = P256.generate(), salt: ByteArray = ByteArray(16).also(random::nextBytes)): ByteArray {
        require(plaintext.size <= 3993) { "payload too large for one Web Push record" }
        val asPublic = P256.raw(sender.public as ECPublicKey)
        val ecdh = KeyAgreement.getInstance("ECDH").run { init(sender.private); doPhase(P256.publicKey(uaPublic), true); generateSecret() }
        val (cek, nonce) = keys(ecdh, authSecret, uaPublic, asPublic, salt)
        val header = salt + byteArrayOf(0, 0, 0x10, 0) + byteArrayOf(asPublic.size.toByte()) + asPublic
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce)) }
        return header + cipher.doFinal(plaintext + byteArrayOf(2)) // 0x02: last record, no padding
    }

    /** The receiving side; used by tests and documented for client authors. */
    fun decrypt(body: ByteArray, uaPrivate: ByteArray, uaPublic: ByteArray, authSecret: ByteArray): ByteArray {
        val salt = body.copyOfRange(0, 16)
        val idLen = body[20].toInt() and 0xff
        val asPublic = body.copyOfRange(21, 21 + idLen)
        val ecdh = KeyAgreement.getInstance("ECDH").run { init(P256.privateKey(uaPrivate)); doPhase(P256.publicKey(asPublic), true); generateSecret() }
        val (cek, nonce) = keys(ecdh, authSecret, uaPublic, asPublic, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce)) }
        val padded = cipher.doFinal(body.copyOfRange(21 + idLen, body.size))
        return padded.copyOfRange(0, padded.indexOfLast { it != 0.toByte() }) // strip the 0x02 delimiter and any padding
    }

    private fun keys(ecdh: ByteArray, auth: ByteArray, uaPublic: ByteArray, asPublic: ByteArray, salt: ByteArray): Pair<ByteArray, ByteArray> {
        val ikm = hkdf(auth, ecdh, "WebPush: info".toByteArray() + byteArrayOf(0) + uaPublic + asPublic, 32)
        val cek = hkdf(salt, ikm, "Content-Encoding: aes128gcm".toByteArray() + byteArrayOf(0), 16)
        val nonce = hkdf(salt, ikm, "Content-Encoding: nonce".toByteArray() + byteArrayOf(0), 12)
        return cek to nonce
    }

    /** HKDF-SHA256 for outputs up to 32 bytes (one expand block). */
    private fun hkdf(salt: ByteArray, ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hmac(salt, ikm)
        return hmac(prk, info + byteArrayOf(1)).copyOf(length)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }
}

/** VAPID (RFC 8292): the server identifies itself to push services with an ES256-signed JWT. */
class Vapid(val keys: KeyPair, private val subject: String) {
    val publicKey: ByteArray = P256.raw(keys.public as ECPublicKey)
    private val b64 = Base64.getUrlEncoder().withoutPadding()

    /** The Authorization header value for a push to [endpoint]. */
    fun authorization(endpoint: String): String {
        val uri = java.net.URI(endpoint)
        val audience = "${uri.scheme}://${uri.authority}"
        val header = b64.encodeToString("""{"typ":"JWT","alg":"ES256"}""".toByteArray())
        val claims = b64.encodeToString("""{"aud":"$audience","exp":${now() / 1000 + 12 * 3600},"sub":"$subject"}""".toByteArray())
        val signature = Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initSign(keys.private); update("$header.$claims".toByteArray()); sign()
        }
        return "vapid t=$header.$claims.${b64.encodeToString(signature)}, k=${b64.encodeToString(publicKey)}"
    }
}
