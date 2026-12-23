package id.nova2.agent

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.FileStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesFileSerializer
import androidx.datastore.tink.AeadSerializer
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.aead.PredefinedAeadParameters
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import id.nova2.agent.identity.DeviceIdentity
import id.nova2.agent.identity.KeystoreKey
import id.nova2.agent.net.CertPinner
import id.nova2.agent.net.Enrollment
import id.nova2.agent.net.RequestSigner
import id.nova2.agent.net.WsGateway
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class AgentApp : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        AeadConfig.register()
        ServiceLocator.init(this, appScope)
    }
}

/** Lazy singletons, no DI framework (CONTRACTS §0). */
object ServiceLocator {
    private lateinit var appContext: android.content.Context
    private lateinit var scope: CoroutineScope

    val prefs: DataStore<Preferences> by lazy {
        val keysetHandle = AndroidKeysetManager.Builder()
            .withSharedPref(appContext, "nova2_keyset", "nova2_keyset_prefs")
            .withKeyTemplate(
                com.google.crypto.tink.KeyTemplates.get("AES256_GCM")
            )
            .withMasterKeyUri("android-keystore://nova2_master_key")
            .build()
            .keysetHandle
        val aead = keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        val file = File(appContext.filesDir, "nova2_prefs")
        PreferenceDataStoreFactory.create(
            storage = FileStorage(
                serializer = AeadSerializer(
                    aead = aead,
                    wrappedSerializer = PreferencesFileSerializer,
                    associatedData = file.absolutePath.encodeToByteArray(),
                ),
                produceFile = { file },
            ),
            scope = scope,
        )
    }

    val deviceIdentity: DeviceIdentity by lazy { DeviceIdentity(prefs) }

    val keystoreKey: KeystoreKey by lazy {
        // KeystoreKey needs deviceId at construction for the attestation challenge;
        // resolved lazily on first use after deviceId is persisted.
        kotlinx.coroutines.runBlocking { deviceIdentity.deviceId() }
            .let { KeystoreKey(it) }
    }

    val signer: RequestSigner by lazy { RequestSigner(keystoreKey) }

    val enrollment: Enrollment by lazy { Enrollment(prefs, keystoreKey) }

    val gateway: WsGateway by lazy {
        WsGateway(
            scope = scope,
            identityProvider = { kotlinx.coroutines.runBlocking { deviceIdentity.deviceId() } },
            signer = signer,
            enrollment = enrollment,
            client = okhttp3.OkHttpClient.Builder()
                .apply { CertPinner.apply(this) }
                .build(),
        )
    }

    fun init(context: android.content.Context, coroutineScope: CoroutineScope) {
        appContext = context.applicationContext
        scope = coroutineScope
    }
}
