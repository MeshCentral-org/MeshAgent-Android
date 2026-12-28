package com.meshcentral.agent

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import android.util.Base64
import android.util.Log
import org.spongycastle.asn1.x500.X500Name
import org.spongycastle.cert.jcajce.JcaX509CertificateConverter
import org.spongycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.spongycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import javax.security.auth.x500.X500Principal

// The certificate MeshCentral uses to recognize this device. The private key stays in Android
// Keystore, where the app can use it but nobody can copy it.
internal object AgentIdentity {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "meshcentral-agent-identity"
    private const val IN_KEYSTORE = "identityInKeystore"
    private const val DAY_MS = 24L * 60L * 60L * 1000L

    // MARK: - Loading the Identity
    fun load(context: Context): Boolean {
        if (agentCertificate != null && agentCertificateKey != null) return true
        val preferences = context.getSharedPreferences("meshagent", Context.MODE_PRIVATE)
        val saved = readSaved(preferences)
        return try {
            val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            if (saved != null) import(store, saved) else if (!store.containsAlias(ALIAS)) generate()
            val certificate = store.getCertificate(ALIAS) as X509Certificate
            val key = store.getKey(ALIAS, null) as PrivateKey
            check(signsFor(key, certificate)) { "The stored key does not match its certificate" }
            agentCertificate = certificate
            agentCertificateKey = key
            // Only remove the old copy once the Keystore key has signed something correctly.
            preferences.edit().putBoolean(IN_KEYSTORE, true).remove("agentCert").remove("agentKey").apply()
            true
        } catch (error: Exception) {
            Log.e("MeshAgent", "Unable to use the Android Keystore identity", error)
            // Keep the identity the server already knows, or this would show up as a new device.
            // If it was already in the Keystore, wait for it instead of making a new one.
            val identity = saved ?: if (preferences.getBoolean(IN_KEYSTORE, false)) null
                else runCatching { generateInPreferences(preferences) }.getOrNull()
            agentCertificate = identity?.first
            agentCertificateKey = identity?.second
            identity != null
        }
    }

    // MARK: - Phones With a Broken Keystore
    // On these phones the key is kept in the app's private settings.
    private fun generateInPreferences(preferences: SharedPreferences): Pair<X509Certificate, PrivateKey> {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, SecureRandom()) }.generateKeyPair()
        val name = X500Name("CN=android.agent.meshcentral.com")
        val now = System.currentTimeMillis()
        val builder = JcaX509v3CertificateBuilder(name, BigInteger(63, SecureRandom()).max(BigInteger.ONE),
            Date(now - DAY_MS), Date(now + 20L * 365L * DAY_MS), name, pair.public)
        val certificate = JcaX509CertificateConverter()
            .getCertificate(builder.build(JcaContentSignerBuilder("SHA256withRSA").build(pair.private)))
        preferences.edit().putString("agentCert", Base64.encodeToString(certificate.encoded, Base64.DEFAULT))
            .putString("agentKey", Base64.encodeToString(pair.private.encoded, Base64.DEFAULT)).apply()
        return Pair(certificate, pair.private)
    }

    // MARK: - Moving an Older Identity
    // Older versions kept the key in the app's settings.
    private fun readSaved(preferences: SharedPreferences): Pair<X509Certificate, PrivateKey>? {
        val certificate = preferences.getString("agentCert", null) ?: return null
        val key = preferences.getString("agentKey", null) ?: return null
        return runCatching {
            Pair(CertificateFactory.getInstance("X509").generateCertificate(
                ByteArrayInputStream(Base64.decode(certificate, Base64.DEFAULT))) as X509Certificate,
                KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.decode(key, Base64.DEFAULT))))
        }.getOrNull()
    }

    private fun import(store: KeyStore, saved: Pair<X509Certificate, PrivateKey>) {
        store.setEntry(ALIAS, KeyStore.PrivateKeyEntry(saved.second, arrayOf(saved.first)),
            KeyProtection.Builder(KeyProperties.PURPOSE_SIGN)
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .build())
    }

    // MARK: - Creating a New Identity
    private fun generate() {
        val now = System.currentTimeMillis()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, KEYSTORE).apply {
            initialize(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .setCertificateSubject(X500Principal("CN=android.agent.meshcentral.com"))
                .setCertificateSerialNumber(BigInteger(63, SecureRandom()).max(BigInteger.ONE))
                .setCertificateNotBefore(Date(now - DAY_MS))
                .setCertificateNotAfter(Date(now + 20L * 365L * DAY_MS))
                .build())
            generateKeyPair()
        }
    }

    // MARK: - Testing the Key
    private fun signsFor(key: PrivateKey, certificate: X509Certificate): Boolean {
        val sample = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val signature = Signature.getInstance("SHA384withRSA").apply { initSign(key); update(sample) }.sign()
        return Signature.getInstance("SHA384withRSA").apply { initVerify(certificate.publicKey); update(sample) }.verify(signature)
    }
}
