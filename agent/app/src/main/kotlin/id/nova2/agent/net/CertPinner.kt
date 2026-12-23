package id.nova2.agent.net

import okhttp3.CertificatePinner

/** Pin-set mirror of res/xml/network_security_config.xml. */
object CertPinner {
    // ponytail: SPKIs are NSC placeholders — replace with real lab CA / endpoint pins
    // before any non-cleartext (TLS) deployment.
    private val NOVA2_LAB_PINS = listOf(
        "sha256/zg/qaTaT6IBAAi/kM8UsavcAbXJSwerQxQ8w7YrwGl8=",
        "sha256/k1DUjCJ3dB5HEk8KoX9MbNuK4tg0C4NqBjJMsPvkD3o=",
        "sha256/84iRzkbkK+M80SZ3v1/ndYqj4UgcSi4S9iEJM5i5J2s=",
    )

    fun pinner(): CertificatePinner {
        val b = CertificatePinner.Builder()
        for (pin in NOVA2_LAB_PINS) b.add("*.nova2.lab.internal", pin)
        return b.build()
    }

    fun apply(builder: okhttp3.OkHttpClient.Builder) {
        builder.certificatePinner(pinner())
        // Conscrypt: not a dependency of this build; OkHttpClient uses the platform
        // Conscrypt automatically on Android. Nothing to insert here.
    }
}
