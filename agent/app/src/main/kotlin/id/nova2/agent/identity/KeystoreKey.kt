package id.nova2.agent.identity

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.interfaces.ECPublicKey

/** EC P-256 signing key in AndroidKeyStore, alias "nova2-device-key" (CONTRACTS §5). */
class KeystoreKey(private val deviceId: String) : id.nova2.agent.net.RequestSigner.KeyProvider {

    private val ks: KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    val keyPair: KeyPair by lazy { getOrCreate() }

    private fun getOrCreate(): KeyPair {
        if (!ks.containsAlias(ALIAS)) generate()
        val priv = ks.getKey(ALIAS, null) as java.security.PrivateKey
        val pub = ks.getCertificate(ALIAS).publicKey as ECPublicKey
        return KeyPair(pub, priv)
    }

    private fun generate() {
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        )
            .setAlgorithmParameterSpec(java.security.spec.ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .apply {
                // setAttestationChallenge requires API 28+; on 26-27 enroll without chain.
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    setAttestationChallenge(deviceId.toByteArray(Charsets.UTF_8))
                }
            }
            .build()
        kpg.initialize(spec)
        kpg.generateKeyPair()
    }

    /** SHA256withECDSA (ASN.1 DER signature), signature created inside the TEE. */
    override fun sign(data: ByteArray): ByteArray {
        val s = Signature.getInstance("SHA256withECDSA")
        s.initSign(keyPair.private)
        s.update(data)
        return s.sign()
    }

    /** X.509 SubjectPublicKeyInfo DER of the device public key. */
    fun publicSpkiDer(): ByteArray = keyPair.public.encoded

    /** KeyMint attestation chain as CBOR array of bstr cert DERs, or null (API 26-27). */
    fun attestationChain(): ByteArray? {
        if (android.os.Build.VERSION.SDK_INT < 28) return null
        val chain = ks.getCertificateChain(ALIAS) ?: return null
        val arr = com.upokecenter.cbor.CBORObject.NewArray()
        for (cert in chain) arr.Add(com.upokecenter.cbor.CBORObject.FromObject(cert.encoded))
        return arr.EncodeToBytes()
    }

    companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "nova2-device-key"
    }
}
