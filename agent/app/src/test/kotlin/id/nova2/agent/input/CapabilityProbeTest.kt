package id.nova2.agent.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityProbeTest {

    @Test
    fun probe_reply_payload_shape() {
        val probe = CapabilityProbe(
            a11y = { true },
            dpc = { false },
            shell = { true },
            projection = { false },
        )
        val p = probe.payload()
        val caps = p["caps"] as Map<*, *>
        assertEquals(true, caps["a11y"])
        assertEquals(false, caps["dpc"])
        assertEquals(true, caps["shell"])
        assertEquals(false, caps["projection"])
        assertEquals(4, caps.size)
    }

    @Test
    fun driver_capability_lambdas_are_evaluated_per_call() {
        var a11yUp = false
        var dpcUp = true
        var shellUp = false
        var projUp = true
        val probe = CapabilityProbe({ a11yUp }, { dpcUp }, { shellUp }, { projUp })

        assertTrue(probe.caps()["dpc"]!!)
        assertTrue(probe.caps()["projection"]!!)
        assertFalse(probe.caps()["a11y"]!!)
        assertFalse(probe.caps()["shell"]!!)

        a11yUp = true
        dpcUp = false
        assertTrue(probe.caps()["a11y"]!!)
        assertFalse(probe.caps()["dpc"]!!)
    }
}
