package app.oreshkov.clikit

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout

/**
 * The terminal's width in columns, asked of the terminal through `java.lang.foreign`, as [VirtualTerminal] asks a
 * Windows console for escape sequences.
 *
 * Shells keep `COLUMNS` to themselves and don't export it, so without this call every table and help page would be
 * laid out for 80 columns. On Windows the answer is the visible window of the console screen buffer behind stdout,
 * from `GetConsoleScreenBufferInfo`; on Linux and macOS it is `ioctl(1, TIOCGWINSZ)`. **Every failure is `null`, never
 * an exception**: a missing symbol, a refusal of native access, an unknown platform or stdout that isn't a terminal
 * all leave the caller with its fallback.
 */
internal object TerminalSize {

    private const val STD_OUTPUT_HANDLE = -11
    private const val STDOUT_FILENO = 1

    /** `CONSOLE_SCREEN_BUFFER_INFO`: three `COORD`s, a `WORD` and a `SMALL_RECT`, all 16-bit, 22 bytes. */
    private const val SCREEN_BUFFER_INFO_BYTES = 22L

    /** `srWindow.Left` and `srWindow.Right`: the window starts after two `COORD`s and a `WORD`. */
    private const val WINDOW_LEFT_OFFSET = 10L
    private const val WINDOW_RIGHT_OFFSET = 14L

    /** `struct winsize`: `ws_row`, `ws_col`, `ws_xpixel`, `ws_ypixel`, each an `unsigned short`. */
    private const val WINSIZE_BYTES = 8L
    private const val WS_COL_OFFSET = 2L

    private val SHORT = ValueLayout.JAVA_SHORT_UNALIGNED

    private val osName: String = System.getProperty("os.name").orEmpty().lowercase()

    /**
     * The `TIOCGWINSZ` request, which differs between kernels; `null` where it isn't known, and on a 32-bit JVM, where
     * `ioctl`'s `unsigned long` request isn't the `long` passed here.
     */
    private val tiocgwinsz: Long? = when {
        ValueLayout.ADDRESS.byteSize() != Long.SIZE_BYTES.toLong() -> null
        osName.startsWith("linux") -> 0x5413L
        osName.startsWith("mac") || osName.startsWith("darwin") -> 0x40087468L
        else -> null
    }

    /** The width, or `null` when it can't be told. Each call asks again: a terminal can be resized. */
    fun columns(): Int? = runCatching {
        when {
            osName.startsWith("windows") -> windowsColumns()
            else -> tiocgwinsz?.let(::posixColumns)
        }
    }.getOrNull()?.takeIf { it > 0 }

    private fun windowsColumns(): Int? {
        val linker = Linker.nativeLinker()
        val lookup = SymbolLookup.libraryLookup("kernel32", Arena.global())
        val getStdHandle = linker.downcallHandle(
            lookup.find("GetStdHandle").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
        )
        val getConsoleScreenBufferInfo = linker.downcallHandle(
            lookup.find("GetConsoleScreenBufferInfo").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        )
        val handle = getStdHandle.invokeExact(STD_OUTPUT_HANDLE) as MemorySegment
        // INVALID_HANDLE_VALUE is -1; no handle means no console, as under a pipe.
        if (handle.address() == 0L || handle.address() == -1L) return null
        Arena.ofConfined().use { arena ->
            val info = arena.allocate(SCREEN_BUFFER_INFO_BYTES, Long.SIZE_BYTES.toLong())
            if (getConsoleScreenBufferInfo.invokeExact(handle, info) as Int == 0) return null
            return windowColumns(info)
        }
    }

    private fun posixColumns(request: Long): Int? {
        val linker = Linker.nativeLinker()
        // ioctl is variadic, and the pointer is its first variadic argument: on macOS on Apple silicon those are
        // passed on the stack, so the descriptor has to say where they start.
        val ioctl = linker.downcallHandle(
            linker.defaultLookup().find("ioctl").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS),
            Linker.Option.firstVariadicArg(2),
        )
        Arena.ofConfined().use { arena ->
            val size = arena.allocate(WINSIZE_BYTES, Long.SIZE_BYTES.toLong())
            if (ioctl.invokeExact(STDOUT_FILENO, request, size) as Int != 0) return null
            return winsizeColumns(size)
        }
    }

    /** The width of the visible window in a `CONSOLE_SCREEN_BUFFER_INFO`, not of the buffer, which can be wider. */
    internal fun windowColumns(info: MemorySegment): Int =
        info.get(SHORT, WINDOW_RIGHT_OFFSET) - info.get(SHORT, WINDOW_LEFT_OFFSET) + 1

    /** `ws_col` of a `struct winsize`; 0 when the terminal doesn't know its size. */
    internal fun winsizeColumns(size: MemorySegment): Int = size.get(SHORT, WS_COL_OFFSET).toInt() and 0xFFFF
}

/**
 * Whether stderr is a terminal, which `System.console()` doesn't tell: on Windows, whether it is on a console; on Linux
 * and macOS, `isatty(2)`. As in [TerminalSize], every failure is `null`, never an exception.
 */
internal object StreamTerminal {
    private const val STDERR_FILENO = 2

    private val osName: String = System.getProperty("os.name").orEmpty().lowercase()

    fun stderr(): Boolean? = runCatching {
        if (osName.startsWith("windows")) {
            VirtualTerminal.isConsole(VirtualTerminal.STD_ERROR_HANDLE)
        } else {
            val linker = Linker.nativeLinker()
            val isatty = linker.downcallHandle(
                linker.defaultLookup().find("isatty").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
            )
            isatty.invokeExact(STDERR_FILENO) as Int == 1
        }
    }.getOrNull()
}
