package id.nova2.agent.input

import org.junit.Assert.assertEquals
import org.junit.Test

class InputCommandTest {

    @Test
    fun kind_mapping_is_exhaustive_and_correct() {
        assertEquals(CommandKind.TAP, InputCommand.Tap(0, 0).kind)
        assertEquals(CommandKind.LONG, InputCommand.Long(0, 0).kind)
        assertEquals(CommandKind.SWIPE, InputCommand.Swipe(0, 0, 1, 1).kind)
        assertEquals(CommandKind.TEXT, InputCommand.Text("x").kind)
        assertEquals(CommandKind.KEY, InputCommand.Key(1).kind)
        assertEquals(CommandKind.GLOBAL, InputCommand.Global(GlobalAction.BACK).kind)
        assertEquals(CommandKind.APP, InputCommand.App("p").kind)
    }

    @Test
    fun defaults_per_contracts() {
        assertEquals(0, InputCommand.Tap(1, 2).displayId)
        assertEquals(0, InputCommand.Long(1, 2).displayId)
        assertEquals(300, InputCommand.Swipe(0, 0, 1, 1).durMs)
    }
}
