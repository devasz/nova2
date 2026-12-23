package id.nova2.agent.telemetry

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.first
import java.util.UUID

/** Event ready for the outbox / `telemetry.batch.events` (CONTRACTS §3). `dataJson` is already redacted. */
data class RedactedEvent(
    val id: String,
    val kind: String, // "ui" | "input" | "touch" | "app"
    val ts: Long,
    val pkg: String?,
    val dataJson: String,
)

/**
 * PII gate: redaction happens BEFORE the row is written (T12).
 * (a) sensitive fields (password/passwd/otp/token/secret/cc, any nesting) → "[REDACTED]"
 * (b) deny-listed packages → event dropped (null)
 * (c) 36-char UUID-looking strings stripped from free-text values → "[UUID]"
 */
class Redactor(
    private val denyList: Set<String> = DEFAULT_DENY_LIST,
    private val idGen: () -> String = { UUID.randomUUID().toString().lowercase() },
    private val now: () -> Long = System::currentTimeMillis,
) {

    /** null = drop the event entirely. */
    fun redact(kind: String, pkg: String?, data: Map<String, Any?>): RedactedEvent? {
        if (pkg != null && pkg in denyList) return null
        return RedactedEvent(idGen(), kind, now(), pkg, Json.write(sanitizeMap(data)))
    }

    companion object {
        val DEFAULT_DENY_LIST = setOf("com.android.systemui", "com.android.settings")

        private val SENSITIVE = setOf("password", "passwd", "otp", "token", "secret", "cc")
        private val UUID_RE =
            Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        private val CAMEL_RE = Regex("([a-z0-9])([A-Z])")
        private val SEGMENT_RE = Regex("[^a-z0-9]+")

        /** Key matches when a token appears as a whole segment ("cc_num", "userPassword") — not substring ("success"). */
        fun isSensitiveKey(key: String): Boolean {
            val lowered = CAMEL_RE.replace(key, "$1 $2").lowercase()
            return SEGMENT_RE.split(lowered).any { it in SENSITIVE }
        }

        fun sanitizeMap(map: Map<*, *>): Map<String, Any?> = map.entries.associate { (k, v) ->
            val key = k.toString()
            key to if (isSensitiveKey(key)) "[REDACTED]" else sanitizeValue(v)
        }

        fun sanitizeValue(v: Any?): Any? = when (v) {
            is String -> v.replace(UUID_RE, "[UUID]")
            is Map<*, *> -> sanitizeMap(v)
            is List<*> -> v.map { sanitizeValue(it) }
            else -> v
        }
    }
}

/** Deny-list extendable via Tink-encrypted DataStore (CONTRACTS §9 style prefs). */
object RedactorPrefs {
    val DENY_LIST_KEY = stringSetPreferencesKey("redact_denylist")

    suspend fun denyList(prefs: DataStore<Preferences>): Set<String> =
        (prefs.data.first()[DENY_LIST_KEY] ?: emptySet()) + Redactor.DEFAULT_DENY_LIST

    suspend fun addToDenyList(prefs: DataStore<Preferences>, pkg: String) {
        prefs.edit { it[DENY_LIST_KEY] = (it[DENY_LIST_KEY] ?: emptySet()) + pkg }
    }
}

/** Minimal JSON writer for redacted event data (values: null/Boolean/Number/String/Map/List). */
internal object Json {
    fun write(v: Any?): String = StringBuilder().also { writeValue(v, it) }.toString()

    private fun writeValue(v: Any?, sb: StringBuilder) {
        when (v) {
            null -> sb.append("null")
            is String -> quote(v, sb)
            is Boolean -> sb.append(v)
            is Int, is Long, is Short, is Byte -> sb.append(v)
            is Double -> if (v.isFinite()) sb.append(v) else quote(v.toString(), sb)
            is Float -> if (v.isFinite()) sb.append(v) else quote(v.toString(), sb)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, value) in v) {
                    if (!first) sb.append(',')
                    first = false
                    quote(k.toString(), sb)
                    sb.append(':')
                    writeValue(value, sb)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in v) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(item, sb)
                }
                sb.append(']')
            }
            else -> quote(v.toString(), sb)
        }
    }

    private fun quote(s: String, sb: StringBuilder) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '' -> sb.append("\\f")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }
}
