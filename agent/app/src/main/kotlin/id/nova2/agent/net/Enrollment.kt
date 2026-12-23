package id.nova2.agent.net

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import id.nova2.agent.identity.KeystoreKey
import kotlinx.coroutines.flow.first

/** Enrollment state machine on top of the gateway frames (CONTRACTS §1, §5). */
class Enrollment(
    private val prefs: DataStore<Preferences>,
    private val key: KeystoreKey,
) {
    private val approvedKey = booleanPreferencesKey("operator_approved")

    suspend fun isApproved(): Boolean = prefs.data.first()[approvedKey] ?: false

    /** `enroll.request` payload: SPKI DER + attestation chain (or null). */
    suspend fun requestPayload(): com.upokecenter.cbor.CBORObject {
        val p = com.upokecenter.cbor.CBORObject.NewMap()
        p.set("pubkey", com.upokecenter.cbor.CBORObject.FromObject(key.publicSpkiDer()))
        key.attestationChain()?.let {
            p.set("attest", com.upokecenter.cbor.CBORObject.FromObject(it))
        }
        return p
    }

    suspend fun markGranted() {
        prefs.edit { it[approvedKey] = true }
    }

    suspend fun clear() {
        prefs.edit { it[approvedKey] = false }
    }

    suspend fun onFrame(type: String, p: com.upokecenter.cbor.CBORObject?): Outcome = when (type) {
        "enroll.pending" -> Outcome.Pending
        "enroll.granted" -> { markGranted(); Outcome.Granted }
        "enroll.denied" -> Outcome.Denied(p?.get("reason")?.AsString() ?: "denied")
        "device_revoked" -> { clear(); Outcome.Revoked(p?.get("reason")?.AsString() ?: "revoked") }
        else -> Outcome.Ignored
    }

    sealed class Outcome {
        object Pending : Outcome()
        object Granted : Outcome()
        data class Denied(val reason: String) : Outcome()
        data class Revoked(val reason: String) : Outcome()
        object Ignored : Outcome()
    }
}
