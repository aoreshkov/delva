package app.oreshkov.clikit

import java.io.BufferedOutputStream
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The real streams, in `PrintStream`s whose charset is decided rather than inherited.
 *
 * The charset is the console's when there is one and UTF-8 when there is not, and that split is the
 * whole point. Since JDK 19 a bare `System.out` encodes with `stdout.encoding`, which is the console
 * charset at a terminal and `native.encoding` otherwise — on Windows the ANSI code page in *both*
 * cases. `PrintStream` substitutes `?` for anything the charset cannot encode and reports nothing,
 * so `demo store get --json > out.json` would silently destroy Cyrillic, CJK or emoji in the
 * payload. The payload has to arrive intact, so the redirected case is UTF-8. Forcing
 * UTF-8 unconditionally is the opposite failure — mojibake at a legacy code page — which is why the
 * terminal case is probed instead.
 *
 * Buffering follows the reader. At a terminal every write is flushed, so output appears as it is
 * produced. Down a pipe stdout is block-buffered — a million JSON lines are a few hundred writes, not
 * a million — and [flush] empties it; [Program.run] flushes when it returns, whatever the outcome,
 * so a command that exits through a failing path still delivers what it wrote. stdout is its own
 * buffered stream on file descriptor 1 rather than `System.out`, which flushes on every write.
 *
 * Every [err] delivers what stdout holds before it writes, so with both streams on one reader, as
 * under `2>&1`, the lines arrive in the order they were written. C stdio doesn't do this, and a C
 * program's stderr overtakes its buffered stdout there. The difference is deliberate: [Output] puts
 * the payload's context on stderr, such as the cursor of the next page, and context that has drifted
 * away from its payload says something false. Notices are few next to payload lines, so the payload
 * stays block-buffered. The order holds for writes from one thread: a line that another thread
 * writes to stderr can still land inside a payload line written in several calls.
 *
 * [payload] takes the payload as UTF-8 bytes, for values too large to hold as a string. Down a pipe
 * and at a UTF-8 terminal they go through as they are; at a terminal with another charset they are
 * decoded and written as text, so the bytes and the text of one command reach the screen alike. Once
 * a write to the real stdout failed, writing more to [payload] throws, so that a command stops
 * producing what nobody takes; [Program.run] turns that into [ExitStatus.IO_ERR], and [stdoutState]
 * decides whether it's worth a message.
 *
 * [Tty.charset] is the same probe [Tty.borderStyle] comes from, so the stream and the box-drawing
 * decision cannot disagree about what the console can render. With only one of the streams redirected
 * there is no such console, and each stream is asked by itself: on Windows, one still on a console
 * gets that console's charset.
 */
public class SystemTerminalIo(
    override val interactive: Boolean = Tty.interactive,
    override val width: Int = Tty.width,
    override val styler: Styler = Styler.Plain,
    override val borderStyle: BorderStyle = Tty.borderStyle,
    private val stdout: PrintStream = RecordedOutput(FileOutputStream(FileDescriptor.out), STDOUT_CHARSET, descriptorOne = true),
    private val stderr: PrintStream = PrintStream(System.err, false, STDERR_CHARSET),
    /**
     * At a terminal, whether it acts on escapes: on Windows, whether the console accepted VT processing, which is asked
     * for whatever the colour decision; elsewhere, yes. Down a pipe, no: nothing is drawn there.
     */
    override val escapesInterpreted: Boolean = interactive && VirtualTerminal.enable(),
    /** At a terminal, whether stderr is one too, as [Tty.errInteractive] tells; down a pipe, no. */
    override val errInteractive: Boolean = interactive && Tty.errInteractive,
    override val errStyler: Styler = styler,
) : TerminalIo, BinaryPayload, InterruptRegistry {

    /**
     * Whether stdout is a pipe or a socket, asked once a write to it failed; only file descriptor 1 can be asked, so a
     * stream the caller gave counts as a file. Replaced by the tests.
     */
    internal var stdoutIsPipe: () -> Boolean = { stdout is RecordedOutput && stdout.descriptorOne && StandardOutput.isPipe() }

    /** A registration; its identity, not its action's, is what closing removes, so one action can be registered twice. */
    private class Registration(val action: () -> Unit)

    /** Newest first. Registered from the handler's thread and read from the shutdown hook's. */
    private val interruptActions = ConcurrentLinkedDeque<Registration>()

    private val hookInstalled = AtomicBoolean(false)

    /** Set by [runAndExit]: with no action registered, the hook says `interrupted`. */
    @Volatile
    private var announceInterrupt = false

    /** Set by [runAndExit] when the program's run ends, after which the JVM shutting down is no interrupt. */
    @Volatile
    private var finished = false

    /** Set by the shutdown hook: stderr no longer waits for stdout, whose reader may take nothing for as long as it lives. */
    @Volatile
    private var stopping = false

    /** Whether this terminal wrote to stdout at all; see [stdoutState]. */
    @Volatile
    private var wroteStdout = false

    private fun markWritten() {
        if (!wroteStdout) wroteStdout = true
    }

    /**
     * Registers [action] to run if the JVM shuts down while it is registered: on Ctrl-C or SIGTERM, which end the JVM
     * through its shutdown hooks rather than through the command. The first call installs this instance's shutdown
     * hook, so the actions run whether the program goes through [runAndExit] or calls [Program.run] itself. A command
     * closes the handle once it has stopped, and so a JVM that exits after it doesn't run the action.
     */
    override fun onInterrupt(action: () -> Unit): AutoCloseable {
        installInterruptHook()
        val registration = Registration(action)
        interruptActions.addFirst(registration)
        return AutoCloseable { interruptActions.remove(registration) }
    }

    /**
     * Installs the shutdown hook, once per instance: it clears a half-drawn progress line, runs the registered actions,
     * and delivers what stdout holds. One hook for all of it, because the JVM runs hooks at once and in no order. With
     * [announce], as [runAndExit] asks, it also says `interrupted` when no action was registered.
     */
    internal fun installInterruptHook(announce: Boolean = false) {
        if (announce) announceInterrupt = true
        if (hookInstalled.compareAndSet(false, true)) {
            try {
                Runtime.getRuntime().addShutdownHook(Thread(::onShutdown, "clikit-interrupt"))
            } catch (_: IllegalStateException) {
                // The JVM is shutting down already, too late for a hook of its own: the process ends as it would have.
            }
        }
    }

    /** The program's run has ended: from here on the hook does nothing. */
    internal fun markFinished() {
        finished = true
    }

    /** The shutdown hook's body; the process ends once it returns, so nothing here waits for stdout's reader without a limit. */
    internal fun onShutdown() {
        if (finished) return
        val delivered = flushBriefly()
        stopping = true
        try {
            Progress.clearShown()
            if (!runInterruptActions() && announceInterrupt) errLine("interrupted")
        } finally {
            // What the actions wrote. A reader that took nothing before takes nothing now.
            if (delivered) flushBriefly()
        }
    }

    /**
     * Flushes stdout, on a thread of its own that this one waits for only so long: with a pipe that is full, the flush,
     * or the write that holds the stream's lock, waits for the reader. Answers whether it got through.
     */
    private fun flushBriefly(): Boolean {
        val flusher = Thread(::flush, "clikit-flush").apply { isDaemon = true }
        flusher.start()
        flusher.join(SHUTDOWN_FLUSH_MILLIS)
        return !flusher.isAlive
    }

    /**
     * Runs the registered actions, newest first; `false` when there are none. One that throws is reported and the rest
     * still run: they are each some part of the program stopping cleanly.
     */
    internal fun runInterruptActions(): Boolean {
        val registrations = interruptActions.toList()
        for (registration in registrations) {
            try {
                registration.action()
            } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
                // An Error too: the actions after this one, and what stdout holds, don't depend on it.
                errEntry("error: ", "while stopping: " + (e.message ?: e::class.simpleName.orEmpty()), styler::red)
            }
        }
        return registrations.isNotEmpty()
    }

    override fun out(text: String) {
        markWritten()
        stdout.print(text)
        if (interactive) stdout.flush()
    }

    /**
     * Writes [text] to stderr at once, after what stdout holds; see the class KDoc. A failed flush of stdout doesn't
     * throw: `PrintStream` records it, and [stdoutState] reports it once the run ends. During a shutdown it writes
     * without waiting for stdout, which the hook delivered first if its reader took it.
     */
    override fun err(text: String) {
        if (!stopping) stdout.flush()
        stderr.print(text)
        stderr.flush()
    }

    override fun flush() {
        stdout.flush()
    }

    /**
     * `PrintStream` swallows a failed write, and only [PrintStream.checkError] tells of it. That flag belongs to the
     * stream, not to this terminal: on a stream the caller shares, such as `System.out` under a protocol's own writer,
     * another writer's failure sets it too. A terminal that wrote nothing has no payload to lose, so it ignores the flag.
     */
    override fun stdoutState(): StdoutState = when {
        !wroteStdout || !stdout.checkError() -> StdoutState.Written
        stdoutIsPipe() -> StdoutState.ReaderGone
        else -> StdoutState.Failed
    }

    override val payload: OutputStream =
        // Down a pipe the bytes go through whatever charset a stream the caller gave has for its text.
        if (stdout.charset() == Charsets.UTF_8 || !(interactive || stdout is RecordedOutput)) {
            object : OutputStream() {
                override fun write(b: Int) {
                    checkTaken()
                    markWritten()
                    stdout.write(b)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    checkTaken()
                    markWritten()
                    stdout.write(b, off, len)
                }

                /** At a terminal, now; down a pipe, when the program's run ends. */
                override fun flush() {
                    if (interactive) stdout.flush()
                }
            }
        } else {
            Utf8TextOutputStream(::out)
        }

    private fun checkTaken() {
        (stdout as? RecordedOutput)?.failure?.let { throw PayloadException(it) }
    }

    override fun readPassword(prompt: String): CharArray? = Tty.readPassword(prompt)

    override fun readLine(prompt: String): String? = Tty.readLine(prompt)

    public companion object {
        private val STDOUT_CHARSET: Charset =
            streamCharset(Tty.interactive, Tty.charset, System.getProperty("stdout.encoding")) { VirtualTerminal.isConsole(VirtualTerminal.STD_OUTPUT_HANDLE) }

        private val STDERR_CHARSET: Charset =
            streamCharset(Tty.interactive, Tty.charset, System.getProperty("stderr.encoding")) { VirtualTerminal.isConsole(VirtualTerminal.STD_ERROR_HANDLE) }

        /**
         * The charset a stream encodes with: the [console]'s when the program is [interactive]; the stream's own
         * [encoding], which the JDK sets to its console's, when only the other streams are redirected; otherwise UTF-8.
         *
         * The fallback is taken here rather than in [Tty.charset], which answers a different
         * question: that one is "what can this console render", and its own no-console fallback is
         * `stdout.encoding` — the very value a redirected payload must not be written with.
         */
        internal fun streamCharset(interactive: Boolean, console: Charset, encoding: String?, onConsole: () -> Boolean): Charset = when {
            interactive -> console
            onConsole() -> encoding?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
            else -> Charsets.UTF_8
        }

        /** How long the shutdown hook waits for stdout's reader, each time. */
        private const val SHUTDOWN_FLUSH_MILLIS = 1_000L

        /**
         * The instance a program actually uses, with colour decided once by [decideColour], for stdout and for
         * stderr, which gets none when it is redirected and stdout isn't, and the width flag applied.
         *
         * `--no-color` and `--width` arrive from the parsed globals, which is why this is a factory
         * rather than an object: the decision needs the command line, and making it twice is how
         * the two halves of a program disagree about whether colour is on.
         */
        public fun create(noColor: Boolean, widthOverride: Int? = null): SystemTerminalIo {
            val colour = decideColour(noColor)
            // The force variables still colour a redirected stderr, as they do a redirected stdout.
            val errColour = if (Tty.errInteractive) colour else decideColour(noColor, interactive = false)
            return SystemTerminalIo(
                width = widthOverride ?: Tty.width,
                styler = Styler(colour),
                errStyler = Styler(errColour),
            )
        }
    }
}

/**
 * A buffered stdout that remembers the first write that failed, which `PrintStream` keeps to itself. [descriptorOne] says
 * that it is on file descriptor 1, the real stdout.
 */
internal class RecordedOutput private constructor(private val sink: Sink, charset: Charset, val descriptorOne: Boolean) :
    PrintStream(BufferedOutputStream(sink, STDOUT_BUFFER_BYTES), false, charset) {

    constructor(out: OutputStream, charset: Charset, descriptorOne: Boolean = false) : this(Sink(out), charset, descriptorOne)

    val failure: IOException? get() = sink.failure

    private class Sink(out: OutputStream) : FilterOutputStream(out) {
        @Volatile
        var failure: IOException? = null

        override fun write(b: Int) = recording { out.write(b) }

        override fun write(b: ByteArray, off: Int, len: Int) = recording { out.write(b, off, len) }

        override fun flush() = recording { out.flush() }

        private inline fun recording(write: () -> Unit) {
            try {
                write()
            } catch (e: IOException) {
                if (failure == null) failure = e
                throw e
            }
        }
    }

    private companion object {
        const val STDOUT_BUFFER_BYTES = 64 * 1024
    }
}

/** Thrown by [SystemTerminalIo.payload] once stdout failed to take what was written before. */
internal class PayloadException(cause: IOException) : IOException("standard output takes no more: ${cause.message}", cause), PayloadLost
