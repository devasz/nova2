package id.nova2.agent.input

/**
 * Aggregates driver capabilities + system state into the `probe.reply`
 * payload shape (CONTRACTS §1): `{"caps":{"a11y":…,"dpc":…,"shell":…,"projection":…}}`.
 * Projection is owned by the capture slice and injected as a lambda; each
 * driver capability is injected as a lambda so JVM tests never need the
 * Android driver instances. Wire-up: `a11y = { CommandKind.TAP in a11yDrv.capabilities() }` etc.
 */
class CapabilityProbe(
    private val a11y: () -> Boolean,
    private val dpc: () -> Boolean,
    private val shell: () -> Boolean,
    private val projection: () -> Boolean,
) {
    /** Full `probe.reply` payload. */
    fun payload(): Map<String, Any> = mapOf("caps" to caps())

    fun caps(): Map<String, Boolean> = mapOf(
        "a11y" to a11y(),
        "dpc" to dpc(),
        "shell" to shell(),
        "projection" to projection(),
    )
}
