package app.oreshkov.clikit

import java.nio.file.Files
import java.nio.file.Path

/**
 * Run by [TerminalWidthTest] at a pseudo-terminal: says what the kit makes of the terminal it runs in. With
 * `-Dfixture.out=<file>` it writes there instead, so it can be started by hand in a console window whose output
 * nothing reads.
 */
fun main() {
    val line = "interactive=${Tty.interactive} columns=${TerminalSize.columns()} width=${Tty.width}"
    val out = System.getProperty("fixture.out")
    if (out == null) println(line) else Files.writeString(Path.of(out), line)
}
