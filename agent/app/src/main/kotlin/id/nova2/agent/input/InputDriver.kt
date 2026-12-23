package id.nova2.agent.input

import android.content.Context

/** Command kinds supported by an [InputDriver] (CONTRACTS §2). */
enum class CommandKind { TAP, LONG, SWIPE, TEXT, KEY, GLOBAL, APP }

enum class GlobalAction { BACK, HOME, RECENTS }

/**
 * One `input.cmd` payload (CONTRACTS §2). Coordinates are device-display
 * pixels in the current rotation; `displayId` defaults to the default display.
 */
sealed class InputCommand {
    data class Tap(val x: Int, val y: Int, val displayId: Int = 0) : InputCommand()
    data class Long(val x: Int, val y: Int, val displayId: Int = 0) : InputCommand()
    data class Swipe(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val durMs: Int = 300) : InputCommand()
    data class Text(val text: String) : InputCommand()
    data class Key(val keycode: Int) : InputCommand()
    data class Global(val action: GlobalAction) : InputCommand()
    data class App(val pkg: String) : InputCommand()

    val kind: CommandKind
        get() = when (this) {
            is Tap -> CommandKind.TAP
            is Long -> CommandKind.LONG
            is Swipe -> CommandKind.SWIPE
            is Text -> CommandKind.TEXT
            is Key -> CommandKind.KEY
            is Global -> CommandKind.GLOBAL
            is App -> CommandKind.APP
        }
}

data class InputResult(val ok: Boolean, val err: String? = null)

interface InputDriver {
    /** Kinds this driver can execute right now. Empty = self-disabled. */
    fun capabilities(): Set<CommandKind>

    suspend fun execute(cmd: InputCommand): InputResult
}

/**
 * Picks the first capable driver per command, in the order given
 * (CONTRACTS §2: DPC > Accessibility > Shell).
 */
class InputRouter(private val drivers: List<InputDriver>) {
    constructor(vararg drivers: InputDriver) : this(drivers.toList())

    /** Union of all drivers' current capabilities (for probe.reply). */
    fun capabilities(): Set<CommandKind> = drivers.flatMap { it.capabilities() }.toSet()

    suspend fun execute(cmd: InputCommand): InputResult {
        val driver = drivers.firstOrNull { cmd.kind in it.capabilities() }
            ?: return InputResult(false, "no capable driver")
        return kotlinx.coroutines.withTimeoutOrNull(5_000) { driver.execute(cmd) }
            ?: InputResult(false, "driver timeout (${driver::class.simpleName})")
    }

    companion object {
        /** Default production router: DPC > Accessibility > Shell. */
        fun default(context: Context, projection: () -> Boolean = { false }): InputRouter =
            InputRouter(DpcDriver(context), AccessibilityDriver(), ShellDriver())
    }
}
