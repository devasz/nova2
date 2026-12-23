package id.nova2.agent.identity

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import java.util.UUID

/** Device identity: CSPRNG UUIDv4 persisted in Tink-encrypted DataStore ("device_id"). */
class DeviceIdentity(private val prefs: DataStore<Preferences>) {

    private val key = stringPreferencesKey("device_id")

    private var cached: String? = null

    /** Reads stored id; generates + persists on first run. Blocking-ish: callers init once. */
    suspend fun deviceId(): String {
        cached?.let { return it }
        val existing = prefs.data.first()[key]
        val id = if (existing != null) existing else {
            val fresh = UUID.randomUUID().toString().lowercase()
            prefs.edit { it[key] = fresh }
            fresh
        }
        cached = id
        return id
    }
}
