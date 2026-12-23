package id.nova2.agent.input

/**
 * T08: injects input via `input ...` shell commands. Only usable when the
 * agent process runs as shell (uid 2000, e.g. via adb) or root; otherwise
 * self-disables (empty capabilities). No Shizuku in v2 —
 * // ponytail: Shizuku binder shell service is the upgrade path if we ever need input without root/shell uid.
 */
class ShellDriver : InputDriver {

    private val uid: Int? = probeUid()

    override fun capabilities(): Set<CommandKind> =
        if (uid == 0 || uid == 2000) CommandKind.entries.toSet() else emptySet()

    override suspend fun execute(cmd: InputCommand): InputResult {
        val args = buildCmd(cmd) ?: return InputResult(false, "unsupported: ${cmd.kind}")
        return if (runCmd(args) == 0) InputResult(true) else trySu(args)
    }

    /** Plain `input` failed — retry once through `su -c` when root is reachable. */
    private fun trySu(args: Array<String>): InputResult {
        val joined = args.joinToString(" ") { quote(it) }
        return if (runCmd(arrayOf("su", "-c", joined)) == 0) {
            InputResult(true)
        } else {
            InputResult(false, "input command failed (uid=$uid)")
        }
    }

    private fun quote(arg: String): String =
        if (arg.any { it.isWhitespace() || it == '"' }) "\"${arg.replace("\"", "\\\"")}\"" else arg

    private fun runCmd(args: Array<String>): Int = try {
        val p = Runtime.getRuntime().exec(args)
        p.inputStream.readBytes()
        p.errorStream.readBytes()
        p.waitFor()
    } catch (e: Exception) {
        -1
    }

    companion object {
        /**
         * Pure command-array builder, one `input` invocation per command kind
         * (CONTRACTS §2). Returns null when the kind has no shell mapping.
         */
        fun buildCmd(cmd: InputCommand): Array<String>? = when (cmd) {
            is InputCommand.Tap -> withDisplay(cmd.displayId, arrayOf("input", "tap", "${cmd.x}", "${cmd.y}"))
            is InputCommand.Long -> withDisplay(
                cmd.displayId,
                // long press = zero-length swipe over the long-press duration
                arrayOf("input", "swipe", "${cmd.x}", "${cmd.y}", "${cmd.x}", "${cmd.y}", "600"),
            )
            is InputCommand.Swipe -> arrayOf(
                "input", "swipe",
                "${cmd.x1}", "${cmd.y1}", "${cmd.x2}", "${cmd.y2}", "${cmd.durMs}",
            )
            // `input text` renders %s as a literal space
            is InputCommand.Text -> arrayOf("input", "text", cmd.text.replace(" ", "%s"))
            is InputCommand.Key -> arrayOf("input", "keyevent", "${cmd.keycode}")
            is InputCommand.Global -> arrayOf(
                "input", "keyevent",
                when (cmd.action) {
                    GlobalAction.BACK -> "4"
                    GlobalAction.HOME -> "3"
                    GlobalAction.RECENTS -> "187"
                },
            )
            is InputCommand.App -> arrayOf("monkey", "-p", cmd.pkg, "-c", "android.intent.category.LAUNCHER", "1")
        }

        // `input -d <displayId> tap x y`
        private fun withDisplay(displayId: Int, args: Array<String>): Array<String> =
            if (displayId == 0) args
            else args.toMutableList().apply { add(1, "-d"); add(2, "$displayId") }.toTypedArray()

        fun probeUid(): Int? = try {
            val p = Runtime.getRuntime().exec(arrayOf("id"))
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            Regex("uid=(\\d+)").find(out)?.groupValues?.get(1)?.toInt()
        } catch (e: Exception) {
            null
        }
    }
}
