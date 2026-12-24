package app.oreshkov.delva.internal.io

import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteBuffer
import java.nio.channels.AsynchronousCloseException
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [FileSystemIo] over the JDK's `FileChannel` and `Files`.
 *
 * A `FileChannel` is interruptible: a thread interrupted in a call closes the channel for every thread that shares
 * it. Delva's calls aren't interruptible instead. They run with the caller's interrupt flag cleared and set it again
 * before they return, so an interrupt is never lost, and a channel that an interrupt closed anyway is reopened.
 *
 * With [mmapReads], files opened read-only — the sealed, fsynced segment files — are read through a shared
 * read-only mapping (FFM `FileChannel.map`) instead of `pread`: one page-cache copy less per read, at the price of a
 * mapping per segment. The mapping is unmapped when the file is closed, which the LSM does before it deletes a
 * compacted segment, so Windows can delete it. Off by default.
 *
 * With [concurrentReads], on by default on Windows, a file opened read-only reads through more than one channel when
 * threads read it at once: Windows' `FileChannel` holds a lock through each positional read, as a read there moves the
 * file's position, so threads sharing one channel read one after another. Elsewhere a positional read takes no lock.
 *
 * With [outlivesDelete], for a reader of files that another process deletes, a file opened read-only stays readable
 * after its name is gone even when an interrupt closes its channel: see [JdkFileIo]. It costs a second handle per file.
 *
 * With [ownerOnly], for files outside the store's directory, only this user may enter the directories it creates, on
 * systems with such permissions; Windows' temporary directory is each user's own.
 *
 * [openChannel] opens every channel; tests replace it to inject failures.
 */
internal class JdkFileSystemIo(
    private val mmapReads: Boolean = false,
    concurrentReads: Boolean? = null,
    private val outlivesDelete: Boolean = false,
    private val ownerOnly: Boolean = false,
    private val openChannel: (Path, Array<OpenOption>) -> FileChannel = { path, options -> FileChannel.open(path, *options) },
) : FileSystemIo {
    override val isWindows: Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    private val concurrentReads: Boolean = concurrentReads ?: isWindows

    override fun open(path: Path, mode: OpenMode): FileIo = withoutInterrupts {
        val channel = openChannel(path, mode.openOptions())
        val concurrent = mode == OpenMode.READ && concurrentReads
        try {
            if (mode == OpenMode.READ && mmapReads) {
                val size = channel.size()
                if (size > 0) {
                    try {
                        return MappedFileIo(path, channel, size)
                    } catch (_: IOException) {
                        // Out of address space or an unmappable file: read it the ordinary way, through a fresh channel.
                    } catch (_: UnsupportedOperationException) {
                    }
                    channel.close()
                    return JdkFileIo(path, READ_OPTIONS, openChannel(path, READ_OPTIONS), openChannel, concurrent)
                }
            }
            val reserve = if (mode == OpenMode.READ && outlivesDelete) openChannel(path, READ_OPTIONS) else null
            JdkFileIo(path, mode.reopenOptions(), channel, openChannel, concurrent, reserve)
        } catch (t: Throwable) {
            channel.close()
            throw t
        }
    }

    override fun exists(path: Path): Boolean = Files.exists(path)

    override fun list(dir: Path): List<Path> {
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { stream -> stream.sorted(compareBy { it.fileName.toString() }).toList() }
    }

    override fun createDirectories(dir: Path) {
        if (ownerOnly && !isWindows) {
            Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(OWNER_ONLY))
        } else {
            Files.createDirectories(dir)
        }
    }

    override fun atomicRename(from: Path, to: Path) {
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    override fun delete(path: Path) {
        Files.deleteIfExists(path)
    }

    override fun syncDirectory(dir: Path) {
        if (isWindows) return
        onOwnThread { openChannel(dir, READ_OPTIONS).use { it.force(true) } }
    }

    /**
     * On Linux and macOS the lock is a POSIX record lock, which belongs to the process, and closing any descriptor of
     * the file releases every such lock the process holds on it. So a second attempt in this JVM must not open the file
     * at all: [lockedPaths] refuses it first, and only the first attempt's channel is ever opened and closed.
     *
     * A second copy of Delva in this JVM, loaded by another class loader, has a set of its own. The JDK knows that the
     * lock is held, but only once the file is open, so a refused attempt keeps its channel in [refused] rather than
     * close it, and the next attempt on the path uses that one.
     */
    override fun tryLock(path: Path): AutoCloseable? = withoutInterrupts {
        val key = lockKey(path)
        if (!lockedPaths.add(key)) return null
        try {
            val channel = refused.remove(key)?.takeIf { it.channel.isOpen && it.fileKey == fileKey(path) }?.channel ?: openChannel(path, LOCK_OPTIONS)
            val lock = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                // Another FileChannel of this JVM, opened outside this class, holds it.
                if (!isWindows) {
                    refused[key] = Refused(channel, fileKey(path))
                    lockedPaths.remove(key)
                    return null
                }
                null
            } catch (t: Throwable) {
                channel.close()
                throw t
            }
            if (lock == null) {
                channel.close()
                lockedPaths.remove(key)
                return null
            }
            val released = AtomicBoolean()
            AutoCloseable {
                // Once only: a second close must not remove the key of a later holder.
                if (!released.compareAndSet(false, true)) return@AutoCloseable
                try {
                    lock.release()
                } finally {
                    try {
                        channel.close()
                    } finally {
                        lockedPaths.remove(key)
                    }
                }
            }
        } catch (t: Throwable) {
            lockedPaths.remove(key)
            throw t
        }
    }

    private companion object {
        /** The lock files this JVM holds, by [lockKey]. */
        val OWNER_ONLY: Set<PosixFilePermission> = PosixFilePermissions.fromString("rwx------")

        val lockedPaths: MutableSet<Path> = ConcurrentHashMap.newKeySet()

        /** Channels of lock files that another copy of this class holds the lock of, by [lockKey]; see [tryLock]. */
        val refused = ConcurrentHashMap<Path, Refused>()

        /** An open [channel] of the file that [fileKey] identifies, which its path may no longer name. */
        class Refused(val channel: FileChannel, val fileKey: Any?)

        fun fileKey(path: Path): Any? = try {
            Files.readAttributes(path, BasicFileAttributes::class.java).fileKey()
        } catch (_: IOException) {
            null
        }

        /**
         * [path] with its directory's real path, so a store reached through a symbolic link is the same key. Not the
         * file's own real path: resolving that would open it, which is what a refused attempt mustn't do, and it may
         * not exist yet. A hard link to the file, or the directory seen through a bind mount, gives another key and
         * isn't caught.
         */
        fun lockKey(path: Path): Path {
            val absolute = path.toAbsolutePath()
            val parent = absolute.parent ?: return absolute.normalize()
            return parent.toRealPath().resolve(absolute.fileName)
        }

        val READ_OPTIONS: Array<OpenOption> = arrayOf(StandardOpenOption.READ)
        val READ_WRITE_OPTIONS: Array<OpenOption> = arrayOf(StandardOpenOption.READ, StandardOpenOption.WRITE)
        val CREATE_NEW_OPTIONS: Array<OpenOption> = arrayOf(StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW)
        val LOCK_OPTIONS: Array<OpenOption> = arrayOf(StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.CREATE)

        fun OpenMode.openOptions(): Array<OpenOption> = when (this) {
            OpenMode.READ -> READ_OPTIONS
            OpenMode.READ_WRITE -> READ_WRITE_OPTIONS
            OpenMode.CREATE_NEW -> CREATE_NEW_OPTIONS
        }

        /** How a channel that an interrupt closed is opened again: the file exists by then. */
        fun OpenMode.reopenOptions(): Array<OpenOption> = if (this == OpenMode.READ) READ_OPTIONS else READ_WRITE_OPTIONS
    }
}

/**
 * Runs [block] with the interrupt flag cleared, again when an interrupt that came in during it closed a channel, and
 * sets the flag again before returning if it was set. For calls whose channels are their own, so a retry starts over.
 */
private inline fun <T> withoutInterrupts(block: () -> T): T {
    var interrupted = Thread.interrupted()
    try {
        while (true) {
            try {
                return block()
            } catch (_: ClosedByInterruptException) {
                Thread.interrupted()
                interrupted = true
            }
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

/**
 * A file read and written through a channel that every thread shares. Positional reads and writes can be repeated, so
 * a call that finds the channel closed by an interrupt (its own or another thread's) reopens it and runs again, unless
 * [close] closed it. A force can't: an interrupted one loses its result. So it runs on its own thread, which no
 * interrupt reaches, and fails if another thread's interrupt closed the channel while it ran.
 *
 * With [concurrentReads], for a file opened read-only, a read that finds the shared channel in use by another read
 * takes a spare channel instead: an idle one, or one it opens, which it keeps for the next such read. A file read by
 * one thread at a time keeps its one channel, and [close] closes the spares too. When no spare can be opened, since the
 * file's name may be gone, the read shares the first channel after all.
 *
 * A file whose name is gone can't be reopened either. [reserve] is a second channel of it that nothing reads, so no
 * interrupt closes it: it takes the shared channel's place when that can't be reopened. From then on the file is read
 * on threads of its own ([onOwnThread]), where no interrupt can close its last channel.
 */
private class JdkFileIo(
    override val path: Path,
    private val reopenOptions: Array<OpenOption>,
    @Volatile private var channel: FileChannel,
    private val openChannel: (Path, Array<OpenOption>) -> FileChannel,
    private val concurrentReads: Boolean = false,
    private var reserve: FileChannel? = null,
) : FileIo {
    private val lock = Any()

    /** Whether [channel] is the last one this file will have; set with it, under [lock]. */
    @Volatile
    private var last = false

    @Volatile
    private var closed = false

    /** Whether a read holds the shared channel, with [concurrentReads]. */
    private val reading = AtomicBoolean()

    /** Idle spare channels, with [concurrentReads]. */
    private val spares = ConcurrentLinkedQueue<FileChannel>()

    override fun read(position: Long, destination: ByteArray, offset: Int, length: Int): Int {
        if (!concurrentReads) return readShared(position, destination, offset, length)
        if (!reading.compareAndSet(false, true)) return readSpare(position, destination, offset, length)
        try {
            return readShared(position, destination, offset, length)
        } finally {
            reading.set(false)
        }
    }

    /**
     * Where the file continues comes from the buffer at each try: a call that an interrupt ends may have moved bytes,
     * and the buffer with them, before it threw.
     */
    private fun readShared(position: Long, destination: ByteArray, offset: Int, length: Int): Int =
        readFully(destination, offset, length) { buffer -> call { it.read(buffer, position + buffer.position() - offset) } }

    private inline fun readFully(destination: ByteArray, offset: Int, length: Int, read: (ByteBuffer) -> Int): Int {
        val buffer = ByteBuffer.wrap(destination, offset, length)
        while (buffer.hasRemaining()) if (read(buffer) < 0) break
        return buffer.position() - offset
    }

    /**
     * A read through a spare channel. A spare that an interrupt closed is dropped and the read starts over on another,
     * as a read of the shared channel does; the caller's interrupt flag is set again before it returns.
     */
    private fun readSpare(position: Long, destination: ByteArray, offset: Int, length: Int): Int {
        var interrupted = Thread.interrupted()
        try {
            while (true) {
                val spare = spares.poll() ?: openSpare() ?: return readShared(position, destination, offset, length)
                val n = try {
                    readFully(destination, offset, length) { buffer -> spare.read(buffer, position + buffer.position() - offset) }
                } catch (e: ClosedChannelException) {
                    if (Thread.interrupted()) interrupted = true
                    spare.close()
                    if (closed) throw e
                    continue
                } catch (t: Throwable) {
                    putBack(spare)
                    throw t
                }
                putBack(spare)
                return n
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /** A new spare channel; null when the file can't be opened again, as when another process deleted it. */
    private fun openSpare(): FileChannel? = synchronized(lock) {
        if (closed) throw ClosedChannelException()
        try {
            if (last) null else openChannel(path, reopenOptions)
        } catch (e: ClosedByInterruptException) {
            throw e
        } catch (_: IOException) {
            null
        }
    }

    /** Keeps [spare] for the next read, unless [close] ran meanwhile. */
    private fun putBack(spare: FileChannel) {
        spares.offer(spare)
        if (closed) closeSpares()
    }

    private fun closeSpares() {
        while (true) (spares.poll() ?: return).close()
    }

    override fun write(position: Long, source: ByteArray, offset: Int, length: Int) {
        val buffer = ByteBuffer.wrap(source, offset, length)
        while (buffer.hasRemaining()) call { it.write(buffer, position + buffer.position() - offset) }
    }

    override fun force(metadata: Boolean) = onOwnThread {
        call { channel ->
            try {
                channel.force(metadata)
            } catch (e: AsynchronousCloseException) {
                if (closed) throw e
                throw IOException("$path was closed by an interrupt during a force; the written bytes are in an unknown state", e)
            }
        }
    }

    override fun truncate(size: Long) {
        call { it.truncate(size) }
    }

    override fun size(): Long = call { it.size() }

    override fun close() = synchronized(lock) {
        closed = true
        try {
            channel.close()
        } finally {
            try {
                reserve?.close()
            } finally {
                closeSpares()
            }
        }
    }

    private inline fun <T> call(crossinline block: (FileChannel) -> T): T {
        var interrupted = Thread.interrupted()
        try {
            while (true) {
                if (last) return onOwnThread { block(channel) }
                val current = channel
                // [last] is set before the channel that nothing may interrupt is in place.
                if (last) continue
                try {
                    return block(current)
                } catch (e: ClosedChannelException) {
                    // A ClosedByInterruptException leaves the flag set; the retry runs without it.
                    if (Thread.interrupted()) interrupted = true
                    reopen(current, e)
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /**
     * Replaces [failed] by a new channel, or by [reserve] when the file can't be opened again, unless another caller did
     * already, or [close] closed the file.
     */
    private fun reopen(failed: FileChannel, cause: ClosedChannelException) {
        synchronized(lock) {
            if (closed) throw cause
            if (channel !== failed) return
            channel = try {
                openChannel(path, reopenOptions)
            } catch (e: IOException) {
                val kept = reserve ?: throw e
                reserve = null
                last = true
                kept
            }
        }
    }
}

/**
 * A read-only file read through a shared mapping. The mapping lives in an `Arena` closed by [close], which
 * releases the addresses: a read after that, or racing it, throws [ClosedChannelException], so the LSM must close a
 * segment before deleting its file, as it already does. A second close does nothing. Reads copy into the caller's array, so nothing refers to the mapping afterwards, and can't be
 * interrupted. Thread-safe.
 */
private class MappedFileIo(override val path: Path, private val channel: FileChannel, private val size: Long) : FileIo {
    private val arena: Arena = Arena.ofShared()
    private val segment: MemorySegment = try {
        channel.map(FileChannel.MapMode.READ_ONLY, 0, size, arena)
    } catch (t: Throwable) {
        arena.close()
        throw t
    }

    override val mapped: Boolean get() = true

    /** Set by [close] before the arena closes, so a read that the closed arena stops can tell why. */
    @Volatile
    private var closed = false

    override fun read(position: Long, destination: ByteArray, offset: Int, length: Int): Int {
        if (position >= size) return 0
        val n = minOf(length.toLong(), size - position).toInt()
        try {
            MemorySegment.copy(segment, ValueLayout.JAVA_BYTE, position, destination, offset, n)
        } catch (e: IllegalStateException) {
            // A read racing close fails as a read of a closed channel does; any other cause is a bug, and stays one.
            if (!closed) throw e
            throw ClosedChannelException().apply { initCause(e) }
        } catch (e: InternalError) {
            // How the JVM reports a page of a mapping that the disk can't read, or that a truncated file lost.
            throw IOException("$path is unreadable at $position", e)
        }
        return n
    }

    override fun write(position: Long, source: ByteArray, offset: Int, length: Int): Unit = throw IOException("$path is mapped read-only")

    override fun force(metadata: Boolean): Unit = throw IOException("$path is mapped read-only")

    override fun truncate(size: Long): Unit = throw IOException("$path is mapped read-only")

    override fun size(): Long = size

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        try {
            arena.close()
        } finally {
            channel.close()
        }
    }
}
