package id.nova2.agent.lifecycle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryPlannerTest {

    @Test
    fun `process kill plans full restart`() {
        assertEquals(RecoveryAction.FullRestart, RecoveryPlanner.plan(RecoveryEvent.ProcessKill))
    }

    @Test
    fun `clean ws close 1000 is ignored - no retry`() {
        assertEquals(RecoveryAction.Ignore, RecoveryPlanner.plan(RecoveryEvent.WsClosed(1000, "bye")))
    }

    @Test
    fun `stale timestamp 4007 backs off without enrollment wipe`() {
        val a = RecoveryPlanner.plan(RecoveryEvent.WsClosed(4007, "stale"))
        assertEquals(RecoveryAction.Backoff(wipeEnrollment = false), a)
    }

    @Test
    fun `replay 4008 backs off without enrollment wipe`() {
        val a = RecoveryPlanner.plan(RecoveryEvent.WsClosed(4008, "replay"))
        assertEquals(RecoveryAction.Backoff(wipeEnrollment = false), a)
    }

    @Test
    fun `other close codes back off without wipe`() {
        for (code in listOf(1006, 1011, 4400, 5000)) {
            val a = RecoveryPlanner.plan(RecoveryEvent.WsClosed(code, "r"))
            assertEquals(RecoveryAction.Backoff(wipeEnrollment = false), a)
        }
    }

    @Test
    fun `boot plans delayed start of 10 seconds`() {
        val a = RecoveryPlanner.plan(RecoveryEvent.Boot)
        assertEquals(RecoveryAction.DelayedStart(RecoveryPlanner.BOOT_SETTLE_MS), a)
        assertEquals(10_000L, RecoveryPlanner.BOOT_SETTLE_MS)
    }

    @Test
    fun `doze entry relies on alarm backstop`() {
        assertEquals(RecoveryAction.RelyOnAlarm, RecoveryPlanner.plan(RecoveryEvent.DozeEntered))
    }

    @Test
    fun `exhaustiveness - every event kind maps to exactly one action type`() {
        val events = listOf(
            RecoveryEvent.ProcessKill,
            RecoveryEvent.WsClosed(1000, ""),
            RecoveryEvent.WsClosed(4007, ""),
            RecoveryEvent.WsClosed(4008, ""),
            RecoveryEvent.WsClosed(9999, ""),
            RecoveryEvent.Boot,
            RecoveryEvent.DozeEntered,
        )
        val actions = events.map { RecoveryPlanner.plan(it) }
        // all sealed subtypes reachable
        assertTrue(actions.any { it is RecoveryAction.FullRestart })
        assertTrue(actions.any { it is RecoveryAction.Ignore })
        assertTrue(actions.any { it is RecoveryAction.Backoff })
        assertTrue(actions.any { it is RecoveryAction.DelayedStart })
        assertTrue(actions.any { it is RecoveryAction.RelyOnAlarm })
        // wipeEnrollment is never true in v2 (revocation is a frame, not a close code)
        actions.filterIsInstance<RecoveryAction.Backoff>().forEach { assertFalse(it.wipeEnrollment) }
    }
}
