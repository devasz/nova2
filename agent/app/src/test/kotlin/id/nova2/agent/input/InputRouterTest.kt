package id.nova2.agent.input

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeDriver(vararg kinds: CommandKind) : InputDriver {
    val caps = kinds.toSet()
    val seen = mutableListOf<InputCommand>()
    var result = InputResult(true)
    override fun capabilities(): Set<CommandKind> = caps
    override suspend fun execute(cmd: InputCommand): InputResult {
        seen += cmd
        return result
    }
}

class InputRouterTest {

    @Test
    fun selects_first_capable_driver_in_declared_order() = kotlinx.coroutines.runBlocking {
        val dpc = FakeDriver(CommandKind.APP)
        val a11y = FakeDriver(CommandKind.TAP, CommandKind.APP, CommandKind.TEXT)
        val shell = FakeDriver(*CommandKind.entries.toTypedArray())
        val router = InputRouter(dpc, a11y, shell)

        // APP goes to DPC even though a11y and shell also handle it.
        assertTrue(router.execute(InputCommand.App("com.x")).ok)
        assertEquals(listOf<InputCommand>(InputCommand.App("com.x")), dpc.seen)
        assertTrue(a11y.seen.isEmpty() && shell.seen.isEmpty())

        // TAP skips DPC (not capable) and lands on a11y.
        assertTrue(router.execute(InputCommand.Tap(1, 2)).ok)
        assertEquals(listOf<InputCommand>(InputCommand.Tap(1, 2)), a11y.seen)
    }

    @Test
    fun no_capable_driver_yields_failure() = kotlinx.coroutines.runBlocking {
        val router = InputRouter(FakeDriver(CommandKind.TAP))
        val r = router.execute(InputCommand.Key(26))
        assertTrue(!r.ok)
        assertEquals("no capable driver", r.err)
    }

    @Test
    fun falls_through_self_disabled_driver() = kotlinx.coroutines.runBlocking {
        val disabled = FakeDriver() // empty caps
        val shell = FakeDriver(CommandKind.TEXT)
        val r = InputRouter(disabled, shell).execute(InputCommand.Text("hi"))
        assertTrue(r.ok)
        assertTrue(disabled.seen.isEmpty())
        assertEquals(1, shell.seen.size)
    }

    @Test
    fun every_command_kind_maps_and_routes() = kotlinx.coroutines.runBlocking {
        val all = FakeDriver(*CommandKind.entries.toTypedArray())
        val router = InputRouter(all)
        val cmds: List<InputCommand> = listOf(
            InputCommand.Tap(1, 2),
            InputCommand.Long(1, 2),
            InputCommand.Swipe(0, 0, 5, 5, 100),
            InputCommand.Text("abc"),
            InputCommand.Key(4),
            InputCommand.Global(GlobalAction.HOME),
            InputCommand.App("com.a"),
        )
        assertEquals(
            listOf(CommandKind.TAP, CommandKind.LONG, CommandKind.SWIPE, CommandKind.TEXT, CommandKind.KEY, CommandKind.GLOBAL, CommandKind.APP),
            cmds.map { it.kind },
        )
        for (c in cmds) assertTrue(router.execute(c).ok)
        assertEquals(cmds, all.seen)
    }
}
