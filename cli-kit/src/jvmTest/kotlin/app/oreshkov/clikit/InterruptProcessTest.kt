package app.oreshkov.clikit

import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Timeout
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [runAndExit]'s shutdown hook, in a real child JVM running [InterruptFixture]: the one place a JVM shutdown during a
 * command, with its hooks and its threads, is real.
 */
// A child process that never stops must fail the build, not hang it; a read from its pipe ignores an interrupt, so
// the test runs on a thread of its own that the timeout can abandon.
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class InterruptProcessTest {

    private val windows = System.getProperty("os.name").lowercase().startsWith("windows")

    private class Stopped(val status: Int, val stderr: String, val stdout: String = "")

    private fun fixture(vararg args: String, direct: Boolean = false, properties: List<String> = emptyList(), stdout: File? = null): Process {
        val java = ProcessHandle.current().info().command().orElseThrow()
        val direction = if (direct) listOf("-Dfixture.direct") else emptyList()
        return ProcessBuilder(
            listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path")) +
                properties + direction + listOf("app.oreshkov.clikit.InterruptFixtureKt") + args,
        ).apply { if (stdout != null) redirectOutput(stdout) }.start()
    }

    /**
     * Starts `fixture serve [args]`, through `Program.run` itself when [direct], waits for it to say it is running, lets
     * [stop] end it, and collects the rest.
     */
    private fun serve(vararg args: String, direct: Boolean = false, stop: (Process) -> Unit): Stopped {
        val process = fixture("serve", *args, direct = direct)
        try {
            // stderr is read only when the fixture failed to start, and so has already exited: read while it runs, it
            // would wait for an end that never comes.
            val stdout = process.inputStream.bufferedReader()
            if (stdout.readLine() != "ready") {
                fail("the fixture did not start: " + process.errorStream.readAllBytes().decodeToString())
            }
            stop(process)
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the fixture did not stop")
            return Stopped(process.exitValue(), process.errorStream.readAllBytes().decodeToString(), stdout.readText())
        } finally {
            process.destroyForcibly()
        }
    }

    /** The fixture exits from inside once its standard input closes. */
    private val closeStdin: (Process) -> Unit = { it.outputStream.close() }

    @Test
    fun `a registered action runs in place of the interrupted notice`() {
        val stopped = serve("--handle", stop = closeStdin)
        assertEquals(3, stopped.status, stopped.stderr)
        assertContains(stopped.stderr, "stopping cleanly")
        assertFalse("interrupted" in stopped.stderr, stopped.stderr)
    }

    @Test
    fun `without one, the process says it was interrupted`() {
        val stopped = serve(stop = closeStdin)
        assertEquals(3, stopped.status, stopped.stderr)
        assertContains(stopped.stderr, "interrupted")
    }

    @Test
    fun `without runAndExit, a registered action still runs`() {
        val stopped = serve("--handle", direct = true, stop = closeStdin)
        assertEquals(3, stopped.status, stopped.stderr)
        assertContains(stopped.stderr, "stopping cleanly")
        assertFalse("interrupted" in stopped.stderr, stopped.stderr)
    }

    @Test
    fun `what stdout still holds is delivered, though nothing is written after it`() {
        val stopped = serve("--leave", stop = closeStdin)
        assertEquals(3, stopped.status, stopped.stderr)
        assertEquals("left in the buffer", stopped.stdout.trim())
    }

    @Test
    fun `a reader that takes nothing doesn't keep the process from ending`() {
        val stopped = serve("--flood") { process ->
            // Long enough for the pipe to fill and the command to wait for a reader; ending sooner would only be easier.
            Thread.sleep(1_000)
            closeStdin(process)
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "the shutdown hook waits for the reader")
        }
        assertEquals(3, stopped.status, stopped.stderr)
        assertContains(stopped.stderr, "interrupted")
    }

    @Test
    fun `text reaches a pipe as UTF-8, whatever the platform's own charset`() {
        val process = fixture("print", properties = listOf("-Dstdout.encoding=windows-1252", "-Dstderr.encoding=windows-1252"))
        try {
            assertEquals(PROBE, process.inputStream.readAllBytes().decodeToString().trim())
            assertEquals(PROBE, process.errorStream.readAllBytes().decodeToString().trim())
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the fixture did not stop")
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun `a reader that leaves ends the command quietly, writing text or bytes`() {
        for (args in listOf(arrayOf("pour"), arrayOf("pour", "--bytes"))) {
            val process = fixture(*args)
            try {
                process.inputStream.read()
                process.inputStream.close()
                val stderr = process.errorStream.readAllBytes().decodeToString()
                assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the fixture did not stop")
                assertEquals("", stderr, args.joinToString(" "))
                assertEquals(ExitStatus.IO_ERR, process.exitValue(), args.joinToString(" "))
            } finally {
                process.destroyForcibly()
            }
        }
    }

    @Test
    fun `a full disk is an error that ends the command, writing text or bytes`() {
        val full = File("/dev/full")
        assumeTrue(full.exists(), "no /dev/full")
        for (args in listOf(arrayOf("pour"), arrayOf("pour", "--bytes"))) {
            val process = fixture(*args, stdout = full)
            try {
                val stderr = process.errorStream.readAllBytes().decodeToString()
                assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the fixture did not stop")
                assertEquals("error: could not write to standard output\n", stderr, args.joinToString(" "))
                assertEquals(ExitStatus.IO_ERR, process.exitValue(), args.joinToString(" "))
            } finally {
                process.destroyForcibly()
            }
        }
    }

    @Test
    fun `an Error is a bug reported on one line, not an interrupt`() {
        val process = fixture("crash")
        try {
            val stderr = process.errorStream.readAllBytes().decodeToString()
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the fixture did not stop")
            assertEquals(ExitStatus.SOFTWARE, process.exitValue(), stderr)
            assertContains(stderr, "internal error: too deep")
            assertFalse("interrupted" in stderr || "\tat " in stderr, stderr)
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun `SIGTERM runs the action, and the exit status stays the platform's`() {
        // On Windows `destroy` terminates the process outright, and no shutdown hook runs.
        assumeFalse(windows, "SIGTERM is POSIX")
        // Through the handle: Process.destroy also closes the process's streams, and stderr is read after it.
        val stopped = serve("--handle") { it.toHandle().destroy() }
        assertEquals(128 + 15, stopped.status, stopped.stderr)
        assertContains(stopped.stderr, "stopping cleanly")
        assertFalse("interrupted" in stopped.stderr, stopped.stderr)
    }
}
