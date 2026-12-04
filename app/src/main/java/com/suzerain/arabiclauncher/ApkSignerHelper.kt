package com.suzerain.arabiclauncher

import android.content.Context
import com.android.apksig.ApkSigner
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate

object ApkSignerHelper {

    private const val KEYSTORE_NAME = "suzerain_launcher.p12"
    private const val KEY_ALIAS = "suzerain_ar"
    private const val STORE_PASS = "suzerain_ar_pass"

    fun signApk(context: Context, alignedApk: File, signedOutputApk: File) {
        val (privateKey, cert) = getOrCreateSigningKey(context)

        val signerConfig = ApkSigner.SignerConfig.Builder(
            KEY_ALIAS,
            privateKey,
            listOf(cert)
        ).build()

        val signer = ApkSigner.Builder(listOf(signerConfig))
            .setInputApk(alignedApk)
            .setOutputApk(signedOutputApk)
            .setV1SigningEnabled(true)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .build()

        signer.sign()
    }

    private fun getOrCreateSigningKey(context: Context): Pair<PrivateKey, X509Certificate> {
        val ksFile = File(context.filesDir, KEYSTORE_NAME)
        val ks = KeyStore.getInstance("PKCS12")
        val pass = STORE_PASS.toCharArray()

        if (ksFile.exists()) {
            FileInputStream(ksFile).use { ks.load(it, pass) }
            val key = ks.getKey(KEY_ALIAS, pass) as PrivateKey
            val cert = ks.getCertificate(KEY_ALIAS) as X509Certificate
            return key to cert
        }

        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val keyPair = kpg.generateKeyPair()
        val cert = SelfSignedCertGenerator.generate(keyPair)

        ks.load(null, null)
        ks.setKeyEntry(KEY_ALIAS, keyPair.private, pass, arrayOf(cert))
        FileOutputStream(ksFile).use { ks.store(it, pass) }

        return keyPair.private to cert
    }
}
