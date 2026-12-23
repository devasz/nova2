package id.nova2.agent.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RedactorTest {

    private fun redactor(vararg deny: String) =
        Redactor(
            denyList = if (deny.isEmpty()) Redactor.DEFAULT_DENY_LIST else deny.toSet(),
            idGen = { "fixed-id" },
            now = { 1234L },
        )

    // --- (a) sensitive fields ---

    @Test
    fun `password field is redacted`() {
        val e = redactor().redact("ui", "com.example", mapOf("password" to "hunter2"))
        assertNotNull(e)
        assertEquals("""{"password":"[REDACTED]"}""", e!!.dataJson)
    }

    @Test
    fun `all sensitive names are redacted`() {
        for (name in listOf("password", "passwd", "otp", "token", "secret", "cc")) {
            val e = redactor().redact("ui", null, mapOf(name to "x"))
            assertEquals("""{"$name":"[REDACTED]"}""", e!!.dataJson)
        }
    }

    @Test
    fun `nested sensitive fields are redacted`() {
        val e = redactor().redact(
            "ui", "com.example",
            mapOf("form" to mapOf("user" to mapOf("otp" to "123456", "name" to "ok"))),
        )
        assertEquals("""{"form":{"user":{"otp":"[REDACTED]","name":"ok"}}}""", e!!.dataJson)
    }

    @Test
    fun `camelCase and snake_case sensitive keys are caught`() {
        assertEquals(
            """{"userPassword":"[REDACTED]"}""",
            redactor().redact("ui", null, mapOf("userPassword" to "x"))!!.dataJson,
        )
        assertEquals(
            """{"cc_number":"[REDACTED]"}""",
            redactor().redact("ui", null, mapOf("cc_number" to "4111"))!!.dataJson,
        )
    }

    @Test
    fun `non-sensitive keys containing substring survive`() {
        // "token" must not trigger on "tokenizer" style false positives; segment match only.
        val e = redactor().redact("ui", null, mapOf("success" to true, "accessed" to 1))
        assertEquals("""{"success":true,"accessed":1}""", e!!.dataJson)
    }

    @Test
    fun `sensitive values inside lists are redacted`() {
        val e = redactor().redact(
            "ui", null,
            mapOf("rows" to listOf(mapOf("secret" to "s"), "plain")),
        )
        assertEquals("""{"rows":[{"secret":"[REDACTED]"},"plain"]}""", e!!.dataJson)
    }

    // --- (b) deny-list ---

    @Test
    fun `deny-listed package is dropped`() {
        assertNull(redactor("com.android.systemui").redact("ui", "com.android.systemui", mapOf("a" to 1)))
    }

    @Test
    fun `default deny list covers systemui and settings`() {
        val r = redactor()
        assertNull(r.redact("ui", "com.android.systemui", mapOf()))
        assertNull(r.redact("ui", "com.android.settings", mapOf()))
        assertNotNull(r.redact("ui", "com.example.app", mapOf()))
    }

    @Test
    fun `null package is kept`() {
        assertNotNull(redactor().redact("touch", null, mapOf("x" to 1)))
    }

    // --- (c) UUID stripping ---

    @Test
    fun `uuid-looking strings in free text are stripped`() {
        val e = redactor().redact(
            "ui", null,
            mapOf("text" to "clicked 123e4567-e89b-12d3-a456-426614174000 today"),
        )
        assertEquals("""{"text":"clicked [UUID] today"}""", e!!.dataJson)
    }

    @Test
    fun `uuid in plain value is stripped`() {
        val e = redactor().redact("app", null, mapOf("instance" to "AABBCCDD-1111-2222-3333-444455556666"))
        assertEquals("""{"instance":"[UUID]"}""", e!!.dataJson)
    }

    @Test
    fun `non-uuid lookalikes survive`() {
        val e = redactor().redact("ui", null, mapOf("short" to "123e456-e89b", "num" to 42))
        assertEquals("""{"short":"123e456-e89b","num":42}""", e!!.dataJson)
    }

    // --- envelope correctness ---

    @Test
    fun `event envelope has id kind ts pkg`() {
        val e = redactor().redact("input", "com.example", mapOf("kind" to "tap"))
        assertEquals("fixed-id", e!!.id)
        assertEquals("input", e.kind)
        assertEquals(1234L, e.ts)
        assertEquals("com.example", e.pkg)
    }

    @Test
    fun `json escaping of quotes and newlines`() {
        val e = redactor().redact("ui", null, mapOf("t" to "say \"hi\"\nline2"))
        assertEquals("""{"t":"say \"hi\"\nline2"}""", e!!.dataJson)
    }

    @Test
    fun `empty data maps to empty json object`() {
        assertEquals("{}", redactor().redact("ui", null, emptyMap())!!.dataJson)
    }

    // --- BatchMath (outbox batching as pure function) ---

    @Test
    fun `batch fit respects event count cap`() {
        val sizes = List(600) { 10 }
        assertEquals(500, BatchMath.fit(sizes))
    }

    @Test
    fun `batch fit respects byte cap`() {
        // 100 KiB each → only 2 fit into 256 KiB
        val sizes = List(10) { 100 * 1024 }
        assertEquals(2, BatchMath.fit(sizes))
    }

    @Test
    fun `batch fit fills exactly to the byte cap`() {
        val size = 64 * 1024
        assertEquals(4, BatchMath.fit(List(10) { size })) // 4 × 64 KiB = 256 KiB exactly
    }

    @Test
    fun `batch fit never returns zero for finite sizes`() {
        assertEquals(1, BatchMath.fit(listOf(BatchMath.MAX_BYTES)))
    }

    @Test
    fun `batch fit empty is zero`() {
        assertEquals(0, BatchMath.fit(emptyList()))
    }
}
