package app.oreshkov.clikit

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Timeout
import java.lang.foreign.Arena
import java.lang.foreign.ValueLayout
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** Where [Tty.width] comes from: `COLUMNS`, then the terminal through [TerminalSize], then 80. */
class TerminalWidthTest {

    private fun width(columns: String?, interactive: Boolean = true, detected: Int? = null): Int =
        Tty.terminalWidth(columns, interactive) { detected }

    @Test
    fun `COLUMNS wins over the terminal, which wins over 80`() {
        assertEquals(100, width("100", detected = 132))
        assertEquals(132, width(null, detected = 132))
        assertEquals(TableRenderer.DEFAULT_WIDTH, width(null, detected = null))
    }

    @Test
    fun `a COLUMNS that is no width falls through to the terminal`() {
        assertEquals(132, width("wide", detected = 132))
        assertEquals(132, width("", detected = 132))
        assertEquals(132, width("12", detected = 132))
    }

    @Test
    fun `a terminal too narrow to lay out in is ignored`() {
        assertEquals(TableRenderer.DEFAULT_WIDTH, width(null, detected = 12))
    }

    @Test
    fun `the terminal is not asked when COLUMNS is set or there is no terminal`() {
        var asked = 0
        val detect = { asked++; 132 }
        assertEquals(100, Tty.terminalWidth("100", interactive = true, detect))
        assertEquals(TableRenderer.DEFAULT_WIDTH, Tty.terminalWidth(null, interactive = false, detect))
        assertEquals(0, asked)
    }

    @Test
    fun `stdout captured by the build is no terminal, and asking says so rather than throwing`() {
        assertNull(TerminalSize.columns())
    }

    @Test
    fun `the console's width is its visible window, not its buffer`() = Arena.ofConfined().use { arena ->
        val info = arena.allocate(22)
        info.set(ValueLayout.JAVA_SHORT_UNALIGNED, 0, 9001.toShort()) // dwSize.X: the buffer
        info.set(ValueLayout.JAVA_SHORT_UNALIGNED, 10, 5.toShort()) // srWindow.Left
        info.set(ValueLayout.JAVA_SHORT_UNALIGNED, 14, 124.toShort()) // srWindow.Right
        assertEquals(120, TerminalSize.windowColumns(info))
    }

    @Test
    fun `ws_col is read unsigned`() = Arena.ofConfined().use { arena ->
        val size = arena.allocate(8)
        size.set(ValueLayout.JAVA_SHORT_UNALIGNED, 0, 40.toShort()) // ws_row
        size.set(ValueLayout.JAVA_SHORT_UNALIGNED, 2, 132.toShort())
        assertEquals(132, TerminalSize.winsizeColumns(size))
        size.set(ValueLayout.JAVA_SHORT_UNALIGNED, 2, 40000.toShort())
        assertEquals(40000, TerminalSize.winsizeColumns(size))
    }

    /**
     * The native call itself, at a real pseudo-terminal: `script` runs [TerminalSizeFixture] at one that `stty` has
     * set to 123 columns. Linux only, where util-linux's `script` takes these flags.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `at a pseudo-terminal the width is the terminal's, unless COLUMNS says otherwise`() {
        assumeTrue(System.getProperty("os.name").lowercase().startsWith("linux"), "Linux only")
        val script = runCatching { ProcessBuilder("script", "--version").start().waitFor() == 0 }
        assumeTrue(script.getOrDefault(false), "no script")

        assertEquals("interactive=true columns=123 width=123", atTerminal(columns = null))
        assertEquals("interactive=true columns=123 width=100", atTerminal(columns = "100"))
    }

    private fun atTerminal(columns: String?): String {
        val java = ProcessHandle.current().info().command().orElseThrow()
        val command = listOf(
            java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"),
            "app.oreshkov.clikit.TerminalSizeFixtureKt",
        ).joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
        // COLUMNS is set by env at the last moment: a shell that inherited it updates it when stty resizes the terminal.
        val environment = if (columns == null) "env -u COLUMNS" else "env COLUMNS=$columns"
        val shell = "stty cols 123 rows 40; exec $environment $command"
        val process = ProcessBuilder("script", "-qec", shell, "/dev/null").redirectErrorStream(true).start()
        try {
            // stdin stays open: an older script ends the session as soon as its input does.
            val output = process.inputStream.readAllBytes().decodeToString()
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "script did not end")
            return output.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("interactive=") }
                ?: fail("the fixture printed nothing recognisable: $output")
        } finally {
            process.destroyForcibly()
        }
    }
}
