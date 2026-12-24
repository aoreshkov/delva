package app.oreshkov.clikit

import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

/**
 * A program for [InterruptProcessTest] to run in a child JVM: `serve` runs until the process is stopped, as a daemon
 * does, and with `--handle` stops cleanly through [onInterrupt]; `crash` throws an Error; `print` writes [PROBE] to both
 * streams; and `pour` writes lines to stdout until it fails, as text or, with `--bytes`, through the payload stream.
 */
private object InterruptFixture {
    val handle = Option.Flag("--handle", help = "Register an interrupt action")

    val leave = Option.Flag("--leave", help = "Leave a line in stdout's buffer, and stop without writing anything")

    val flood = Option.Flag("--flood", help = "Write to stdout for as long as it takes something")

    val serve = CommandSpec("serve", "Run until stopped", options = listOf(handle, leave, flood))

    val print = CommandSpec("print", "Print text no legacy code page holds")

    val bytes = Option.Flag("--bytes", help = "Write to the payload stream")

    val pour = CommandSpec("pour", "Write far more than anyone reads", options = listOf(bytes))

    val crash = CommandSpec("crash", "Throw an Error")

    val program = Program(
        CommandSpec("fixture", subcommands = listOf(serve, crash, print, pour)),
        "fixture 1",
        mapOf(
            crash to CommandHandler { throw StackOverflowError("too deep") },
            print to CommandHandler { context ->
                context.io.outLine(PROBE)
                context.io.errLine(PROBE)
                ExitStatus.OK
            },
            pour to CommandHandler { context ->
                val payload = context.io.payloadStream()
                val line = ("x".repeat(99) + "\n").toByteArray()
                var lines = 0
                while (lines < POURED_LINES && (context.values[bytes] || context.io.stdoutState() == StdoutState.Written)) {
                    if (context.values[bytes]) payload.write(line) else context.io.out(line.decodeToString())
                    lines++
                }
                // Reached only when nothing stopped it.
                if (lines == POURED_LINES) context.io.errLine("poured it all")
                ExitStatus.OK
            },
            serve to CommandHandler { context ->
                if (context.values[handle]) context.onInterrupt { context.io.errLine("stopping cleanly") }
                // Ends the JVM from inside once standard input closes: a shutdown `run` never returns from, as a
                // signal's is, but one a test can cause on every OS.
                Thread {
                    System.`in`.readAllBytes()
                    exitProcess(EXIT_ON_EOF)
                }.apply { isDaemon = true }.start()
                context.io.outLine("ready")
                context.io.flush()
                if (context.values[leave]) {
                    context.onInterrupt {}
                    context.io.outLine("left in the buffer")
                }
                while (context.values[flood]) context.io.outLine("x".repeat(99))
                CountDownLatch(1).await()
                ExitStatus.OK
            },
        ),
    )

    const val EXIT_ON_EOF = 3

    /** 200 MB, more than any pipe holds. */
    const val POURED_LINES = 2_000_000
}

/** Cyrillic, CJK and an emoji. */
internal const val PROBE = "Кэш日本🔑"

/**
 * The fixture's entry point: `java -cp <test classpath> app.oreshkov.clikit.InterruptFixtureKt <command>`.
 * With `-Dfixture.direct`, it calls `Program.run` on a terminal of its own, as a program that doesn't use `runAndExit`
 * does.
 */
fun main(args: Array<String>) {
    if (System.getProperty("fixture.direct") != null) {
        exitProcess(InterruptFixture.program.run(args, SystemTerminalIo.create(noColor = true)))
    }
    InterruptFixture.program.runAndExit(args)
}
