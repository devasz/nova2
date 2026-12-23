package id.nova2.agent.net

import com.upokecenter.cbor.CBORObject

/** PeterO CBOR wrapper. Default [CBORObject.EncodeToBytes] is canonical
 *  (keys sorted by length then bytewise) — matches the Go server's
 *  fxamacker `CanonicalEncOptions` used for signBytes. */
object CborCodec {
    fun encode(o: CBORObject): ByteArray = o.EncodeToBytes()
    fun decode(b: ByteArray): CBORObject = CBORObject.DecodeFromBytes(b)
}
