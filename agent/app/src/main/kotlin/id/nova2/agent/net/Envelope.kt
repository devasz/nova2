package id.nova2.agent.net

import com.upokecenter.cbor.CBORObject
import com.upokecenter.cbor.CBORType

/** WS envelope (CONTRACTS §1). [p] stays a [CBORObject] so every frame type fits. */
class Envelope(
    val v: Int = PROTOCOL_VERSION,
    val t: String,
    val seq: Long = 0,
    var d: String,
    val ts: Long,
    var n: String,
    val cg: Long = 0,
    val cid: String? = null,
    var sig: ByteArray? = null,
    val p: CBORObject? = null,
) {
    fun encode(): ByteArray = CborCodec.encode(toCbor())

    fun toCbor(): CBORObject {
        val m = CBORObject.NewMap()
        m.set("v", CBORObject.FromObject(v.toLong()))
        m.set("t", CBORObject.FromObject(t))
        m.set("seq", CBORObject.FromObject(seq))
        m.set("d", CBORObject.FromObject(d))
        m.set("ts", CBORObject.FromObject(ts))
        m.set("n", CBORObject.FromObject(n))
        m.set("cg", CBORObject.FromObject(cg))
        cid?.let { m.set("cid", CBORObject.FromObject(it)) }
        sig?.let { m.set("sig", CBORObject.FromObject(it)) }
        p?.let { m.set("p", it) }
        return m
    }

    /** utf8(v|t|seq|d|ts|n|cg|cid) + payload bytes (raw bstr, else canonical CBOR of p).
     *  Must byte-match the Go server's `signString` in server/internal/api/envelope.go. */
    fun signBytes(): ByteArray {
        val head = "$v|$t|$seq|$d|$ts|$n|$cg|${cid ?: ""}".toByteArray(Charsets.UTF_8)
        return when {
            p == null -> head
            p.type == CBORType.ByteString -> head + p.GetByteString()
            else -> head + p.EncodeToBytes()
        }
    }

    override fun toString(): String =
        "Envelope(t=$t, seq=$seq, d=$d, ts=$ts, cg=$cg, cid=$cid, sig=${sig != null}, p=$p)"

    companion object {
        const val PROTOCOL_VERSION = 2

        fun decode(bytes: ByteArray): Envelope {
            val m = CborCodec.decode(bytes)
            require(m.type == CBORType.Map) { "envelope is not a CBOR map" }
            fun str(k: String): String? = m.get(k)?.takeIf { it.type == CBORType.TextString }?.AsString()
            fun lng(k: String): Long = m.get(k)?.AsInt64() ?: 0L
            fun bstr(k: String): ByteArray? = m.get(k)?.takeIf { it.type == CBORType.ByteString }?.GetByteString()
            val rawP = m.get("p")
            return Envelope(
                v = lng("v").toInt(),
                t = str("t") ?: "",
                seq = lng("seq"),
                d = str("d") ?: "",
                ts = lng("ts"),
                n = str("n") ?: "",
                cg = lng("cg"),
                cid = str("cid"),
                sig = bstr("sig"),
                p = rawP?.takeIf { !it.isNull() },
            )
        }
    }
}
