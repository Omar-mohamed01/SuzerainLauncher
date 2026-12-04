package com.suzerain.arabiclauncher

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * مولّد شهادة X.509 v3 ذاتية التوقيع بـ Pure Java بدون الاعتماد على BouncyCastle.
 */
object SelfSignedCertGenerator {

    fun generate(keyPair: KeyPair): X509Certificate {
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 86_400_000L)
        val notAfter = Date(now + 25L * 365L * 86_400_000L)
        val serial = BigInteger.valueOf(now)

        val tbsCert = buildTbsCertificate(
            serial = serial,
            notBefore = notBefore,
            notAfter = notAfter,
            subjectPublicKeyInfo = keyPair.public.encoded
        )

        val sig = Signature.getInstance("SHA256withRSA")
        sig.initSign(keyPair.private)
        sig.update(tbsCert)
        val sigBytes = sig.sign()

        val sigAlgId = seq(
            oid(intArrayOf(1, 2, 840, 113549, 1, 1, 11)),
            byteArrayOf(0x05, 0x00)
        )

        val certDer = seq(
            tbsCert,
            sigAlgId,
            bitString(sigBytes)
        )

        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    }

    private fun buildTbsCertificate(
        serial: BigInteger,
        notBefore: Date,
        notAfter: Date,
        subjectPublicKeyInfo: ByteArray
    ): ByteArray {
        val version = explicitTag(0, integer(BigInteger.valueOf(2)))
        val serialDer = integer(serial)
        val sigAlg = seq(
            oid(intArrayOf(1, 2, 840, 113549, 1, 1, 11)),
            byteArrayOf(0x05, 0x00)
        )
        val cn = seq(
            set(
                seq(
                    oid(intArrayOf(2, 5, 4, 3)),
                    utf8String("SuzerainArabicLauncher")
                )
            )
        )
        val validity = seq(
            utcTime(notBefore),
            utcTime(notAfter)
        )
        return seq(version, serialDer, sigAlg, cn, validity, cn, subjectPublicKeyInfo)
    }

    private fun utcTime(date: Date): ByteArray {
        val sdf = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return tlv(0x17, sdf.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun utf8String(s: String) = tlv(0x0C, s.toByteArray(Charsets.UTF_8))
    private fun integer(v: BigInteger) = tlv(0x02, v.toByteArray())
    private fun bitString(b: ByteArray) = tlv(0x03, byteArrayOf(0x00) + b)
    private fun seq(vararg parts: ByteArray) = tlv(0x30, concat(*parts))
    private fun set(vararg parts: ByteArray) = tlv(0x31, concat(*parts))
    private fun explicitTag(tag: Int, content: ByteArray) = tlv(0xA0 or tag, content)

    private fun oid(arcs: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            val stack = mutableListOf<Int>()
            stack.add(v and 0x7F)
            v = v ushr 7
            while (v > 0) {
                stack.add((v and 0x7F) or 0x80)
                v = v ushr 7
            }
            for (j in stack.indices.reversed()) out.write(stack[j])
        }
        return tlv(0x06, out.toByteArray())
    }

    private fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 128 -> out.write(len)
            len < 256 -> { out.write(0x81); out.write(len) }
            len < 65536 -> { out.write(0x82); out.write(len ushr 8); out.write(len and 0xFF) }
            else -> {
                out.write(0x83)
                out.write((len ushr 16) and 0xFF)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) out.write(p)
        return out.toByteArray()
    }
}
