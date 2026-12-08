package com.phonebridge

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** URL-safe base64 without padding (same as the iPhone page). */
object B64 {
    private const val A = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun enc(b: ByteArray): String {
        val sb = StringBuilder((b.size * 4 + 2) / 3)
        var i = 0
        while (i + 2 < b.size) {
            val n = ((b[i].toInt() and 0xff) shl 16) or ((b[i + 1].toInt() and 0xff) shl 8) or (b[i + 2].toInt() and 0xff)
            sb.append(A[(n shr 18) and 63]).append(A[(n shr 12) and 63]).append(A[(n shr 6) and 63]).append(A[n and 63])
            i += 3
        }
        val rem = b.size - i
        if (rem == 1) {
            val n = (b[i].toInt() and 0xff) shl 16
            sb.append(A[(n shr 18) and 63]).append(A[(n shr 12) and 63])
        } else if (rem == 2) {
            val n = ((b[i].toInt() and 0xff) shl 16) or ((b[i + 1].toInt() and 0xff) shl 8)
            sb.append(A[(n shr 18) and 63]).append(A[(n shr 12) and 63]).append(A[(n shr 6) and 63])
        }
        return sb.toString()
    }

    fun dec(s: String): ByteArray? {
        val clean = s.trim().trimEnd('=').replace('+', '-').replace('/', '_')
        val out = ByteArrayOutputStream(clean.length * 3 / 4 + 1)
        var buf = 0
        var bits = 0
        for (ch in clean) {
            val v = A.indexOf(ch)
            if (v < 0) return null
            buf = ((buf shl 6) or v) and 0xffffff
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buf shr bits) and 0xff)
            }
        }
        return out.toByteArray()
    }
}

/** AES-256-GCM end-to-end encryption shared with the iPhone page. */
object Crypto {
    private val rnd = SecureRandom()

    fun newKey(): ByteArray = ByteArray(32).also { rnd.nextBytes(it) }

    fun randomId(): String = hex(ByteArray(4).also { rnd.nextBytes(it) })

    /** Topic id = first 12 bytes of SHA-256(key), hex. Reveals nothing about the key. */
    fun topicId(key: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(key).copyOfRange(0, 12))

    fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) {
            val v = x.toInt() and 0xff
            sb.append("0123456789abcdef"[v shr 4]).append("0123456789abcdef"[v and 15])
        }
        return sb.toString()
    }

    /** Returns "1.<iv>.<ciphertext+tag>". */
    fun encrypt(key: ByteArray, plain: ByteArray): String {
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return "1." + B64.enc(iv) + "." + B64.enc(c.doFinal(plain))
    }

    /** Returns null if the message is not ours or was tampered with. */
    fun decrypt(key: ByteArray, text: String): ByteArray? {
        val p = text.trim().split('.')
        if (p.size != 3 || p[0] != "1") return null
        val iv = B64.dec(p[1]) ?: return null
        val ct = B64.dec(p[2]) ?: return null
        if (iv.size != 12 || ct.size < 16) return null
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            c.doFinal(ct)
        } catch (e: Exception) {
            null
        }
    }
}
