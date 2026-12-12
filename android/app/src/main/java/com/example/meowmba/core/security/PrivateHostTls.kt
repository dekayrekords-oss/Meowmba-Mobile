package com.example.meowmba.core.security

import okhttp3.OkHttpClient
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Optional leaf pin for a private host. Blank keeps the platform TLS policy. */
object PrivateHostTls {
    private val hex = Regex("[0-9a-fA-F]{64}")

    fun validatePin(pin: String): String {
        val normalized = pin.trim().lowercase()
        require(normalized.isEmpty() || hex.matches(normalized)) {
            "Private-host certificate fingerprint must be exactly 64 hexadecimal characters"
        }
        return normalized
    }

    fun configure(builder: OkHttpClient.Builder, pin: String): OkHttpClient.Builder {
        val normalized = validatePin(pin)
        if (normalized.isEmpty()) return builder
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as java.security.KeyStore?)
        val platform = factory.trustManagers.filterIsInstance<X509TrustManager>().single()
        val pinned = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = platform.checkClientTrusted(chain, authType)
            override fun getAcceptedIssuers(): Array<X509Certificate> = platform.acceptedIssuers
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                if (chain.isEmpty()) throw CertificateException("Missing server certificate")
                chain[0].checkValidity()
                try { platform.checkServerTrusted(chain, authType) }
                catch (e: CertificateException) {
                    if (fingerprint(chain[0]) != normalized) throw CertificateException("Private-host certificate trust failed", e)
                }
                if (fingerprint(chain[0]) != normalized) throw CertificateException("Private-host certificate fingerprint mismatch")
            }
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(pinned), null)
        return builder.sslSocketFactory(context.socketFactory, pinned)
    }

    fun fingerprint(certificate: X509Certificate): String = MessageDigest.getInstance("SHA-256")
        .digest(certificate.encoded).joinToString("") { "%02x".format(it) }
}
