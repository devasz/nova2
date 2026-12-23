package id.nova2.agent.net

import com.upokecenter.cbor.CBORObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/** JVM-only WsGateway behavior that doesn't need a live socket. */
class WsGatewayTest {
    private class NoopListener : WsGateway.Listener {
        override suspend fun helloPayload(): CBORObject? = null
        override fun onFrame(type: String, p: CBORObject?) {}
    }

    @Test
    fun `starts in Disconnected and transitions on connect`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val gw = WsGateway(
            scope = scope,
            identityProvider = { "d1" },
            listenerOverride = NoopListener(),
        )
        assertEquals(GatewayState.Disconnected, gw.state.value)
        gw.connect("ws://127.0.0.1:1/gw") // dead port; runLoop sets Connecting
        // wait briefly for the coroutine to set Connecting
        val deadline = System.currentTimeMillis() + 5_000
        while (gw.state.value == GatewayState.Disconnected && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertEquals(GatewayState.Connecting, gw.state.value)
        gw.stop()
        scope.cancel()
    }

    @Test
    fun `send enqueues without throwing when disconnected`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val gw = WsGateway(
            scope = scope,
            identityProvider = { "d1" },
            listenerOverride = NoopListener(),
        )
        gw.send("ping", CBORObject.Null, cid = "c1")
        gw.stop()
        scope.cancel()
    }
}

/** Envelope framing behavior WsGateway relies on for signed frames. */
class GatewaySigningFlowTest {
    private class TestKey : RequestSigner.KeyProvider {
        val signed = mutableListOf<ByteArray>()
        override fun sign(data: ByteArray): ByteArray {
            signed.add(data)
            return ByteArray(64) { 1 }
        }
    }

    @Test
    fun `signed envelope carries sig and correct signBytes`() {
        val key = TestKey()
        val signer = RequestSigner(key)
        val p = CBORObject.NewMap()
        p.set("ok", CBORObject.FromObject(true))
        val env = Envelope(
            t = "input.result", seq = 1, d = "d1", ts = 123L,
            n = signer.newNonce(), p = p,
        )
        signer.sign(env)
        assertTrue(env.sig != null && env.sig!!.isNotEmpty())
        assertEquals(1, key.signed.size)
        // replay check: signBytes of the decoded wire form matches what was signed
        val decoded = Envelope.decode(env.encode())
        assertTrue(decoded.signBytes().contentEquals(key.signed[0]))
    }
}

/** SecureRandom nonce entropy sanity via the same path WsGateway uses. */
class NonceEntropyTest {
    @Test
    fun `secure random nonces do not collide`() {
        val rng = SecureRandom()
        val seen = HashSet<String>(50_000)
        repeat(50_000) {
            val b = ByteArray(8); rng.nextBytes(b)
            assertTrue(seen.add(b.joinToString("") { "%02x".format(it) }))
        }
    }
}
