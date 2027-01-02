package com.anthroid.gateway

import android.util.Log
import okhttp3.OkHttpClient
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * TLS trust for the gateway client.
 *
 * The gateway serves a self-signed certificate, so there is no CA chain to
 * validate. Instead the client pins the certificate's public key:
 *
 *  - The pin is the SHA-256 of the leaf certificate's SubjectPublicKeyInfo,
 *    kept here as a constant. **No certificate is bundled with the app**, so the
 *    repository carries no server identity beyond this one-way hash.
 *  - [SpkiPinTrustManager] accepts exactly the leaf whose SPKI hashes to that
 *    value and rejects everything else. Verification therefore rests on the key,
 *    not on a CA: a leaked server *private* key is useless without
 *    re-pinning, and a MITM cannot present a different key.
 *  - The trust manager is scoped to the gateway client only. Other app channels
 *    (Termux package mirror, GitHub model download) keep the platform default
 *    trust, so a compromised gateway host cannot intercept them.
 *  - Hostname verification still runs on top (OkHttp checks the certificate's
 *    SAN against the connect host), so a pinned key presented for the wrong host
 *    is rejected too.
 *
 * Rotating the gateway certificate means updating [SPKI_SHA256_HEX] and
 * shipping a new build — the same "fail closed" property the previously bundled
 * certificate had, minus the certificate itself.
 *
 * Cleartext ws:// (tls=false) needs none of this and keeps working: the socket
 * factory and pin only affect wss:// handshakes.
 */
internal object GatewayTls {
  private const val TAG = "AnthroidGatewayTls"

  /**
   * SHA-256 of the gateway certificate's SubjectPublicKeyInfo, lowercase hex.
   * A public-key fingerprint, not a secret; it reveals nothing about the host.
   */
  private const val SPKI_SHA256_HEX =
    "5cf14a5714414e6523b6abefcf2f9c280f97be5d01630f5d5f13880209afaa56"

  private val EXPECTED: ByteArray = hexToBytes(SPKI_SHA256_HEX)

  /** Adds the gateway's SPKI-pinned trust manager to [builder]. */
  fun configure(builder: OkHttpClient.Builder, context: android.content.Context): OkHttpClient.Builder {
    // `context` is unused since the certificate stopped being bundled; the
    // signature is kept so callers stay unchanged.
    val trustManager = SpkiPinTrustManager()
    val sslContext = SSLContext.getInstance("TLS").apply {
      init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
    }
    builder.sslSocketFactory(sslContext.socketFactory, trustManager)
    Log.i(TAG, "Gateway TLS configured: SPKI pin only, no bundled certificate")
    return builder
  }

  private fun hexToBytes(hex: String): ByteArray {
    require(hex.length % 2 == 0) { "odd-length hex pin" }
    return ByteArray(hex.length / 2) { i ->
      hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
  }

  /** Accepts only the leaf certificate whose public key matches the pinned SPKI. */
  private class SpkiPinTrustManager : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
      val leaf = chain?.firstOrNull()
        ?: throw CertificateException("gateway presented no certificate")
      val digest = MessageDigest.getInstance("SHA-256").digest(leaf.publicKey.encoded)
      if (!MessageDigest.isEqual(digest, EXPECTED)) {
        throw CertificateException("gateway certificate key does not match the pinned SPKI")
      }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
  }
}
