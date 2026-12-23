package id.nova2.agent.input

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ShellDriverTest {

    private fun cmd(vararg parts: String) = parts

    @Test
    fun tap_builds_input_tap() {
        assertArrayEquals(cmd("input", "tap", "100", "200"), ShellDriver.buildCmd(InputCommand.Tap(100, 200)))
    }

    @Test
    fun long_press_is_zero_length_swipe() {
        assertArrayEquals(
            cmd("input", "swipe", "10", "20", "10", "20", "600"),
            ShellDriver.buildCmd(InputCommand.Long(10, 20)),
        )
    }

    @Test
    fun swipe_includes_duration() {
        assertArrayEquals(
            cmd("input", "swipe", "0", "0", "500", "900", "350"),
            ShellDriver.buildCmd(InputCommand.Swipe(0, 0, 500, 900, 350)),
        )
    }

    @Test
    fun text_escapes_spaces() {
        assertArrayEquals(cmd("input", "text", "hi%sworld"), ShellDriver.buildCmd(InputCommand.Text("hi world")))
    }

    @Test
    fun key_uses_keyevent_keycode() {
        assertArrayEquals(cmd("input", "keyevent", "26"), ShellDriver.buildCmd(InputCommand.Key(26)))
    }

    @Test
    fun global_maps_to_keycodes() {
        assertArrayEquals(cmd("input", "keyevent", "4"), ShellDriver.buildCmd(InputCommand.Global(GlobalAction.BACK)))
        assertArrayEquals(cmd("input", "keyevent", "3"), ShellDriver.buildCmd(InputCommand.Global(GlobalAction.HOME)))
        assertArrayEquals(cmd("input", "keyevent", "187"), ShellDriver.buildCmd(InputCommand.Global(GlobalAction.RECENTS)))
    }

    @Test
    fun app_uses_monkey_launcher_launch() {
        assertArrayEquals(
            cmd("monkey", "-p", "com.example", "-c", "android.intent.category.LAUNCHER", "1"),
            ShellDriver.buildCmd(InputCommand.App("com.example")),
        )
    }

    @Test
    fun nonzero_displayId_injects_flag() {
        assertArrayEquals(
            cmd("input", "-d", "2", "tap", "1", "2"),
            ShellDriver.buildCmd(InputCommand.Tap(1, 2, displayId = 2)),
        )
        // default display: no flag
        assertArrayEquals(
            cmd("input", "tap", "1", "2"),
            ShellDriver.buildCmd(InputCommand.Tap(1, 2)),
        )
    }
}
