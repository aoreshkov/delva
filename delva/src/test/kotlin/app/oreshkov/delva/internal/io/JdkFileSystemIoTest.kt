package app.oreshkov.delva.internal.io

import app.oreshkov.delva.CreationOptions
import app.oreshkov.delva.JsonQueryValue
import app.oreshkov.delva.KeyValueQuery
import app.oreshkov.delva.ResultMode
import app.oreshkov.delva.StoreLockedException
import app.oreshkov.delva.StoreOptions
import app.oreshkov.delva.internal.engine.Engine
import app.oreshkov.delva.internal.engine.EngineOptions
import app.oreshkov.delva.internal.engine.documents
import app.oreshkov.delva.internal.log.LogOptions
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The real file system: the operations the engine relies on, on the OS the tests run on (Linux and Windows). */
class JdkFileSystemIoTest {
    private fun <T> withTempDir(block: (Path) -> T): T {
        val dir = Files.createTempDirectory("delva-io")
        try {
            return block(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `directories for temporary files are their owner's alone`() = withTempDir { dir ->
        val io = JdkFileSystemIo(ownerOnly = true)
        val scratch = dir.resolve("a").resolve("b")
        io.createDirectories(scratch)
        assertTrue(Files.isDirectory(scratch))
        if (!io.isWindows) assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(scratch)))
    }

    @Test
    fun `files, renames, deletes, listing and locks`() = withTempDir { dir ->
        val io = JdkFileSystemIo()
        io.createDirectories(dir.resolve("a/b"))
        val file = dir.resolve("a/b/x")
        io.open(file, OpenMode.CREATE_NEW).use { f ->
            f.write(0, "hello".toByteArray(), 0, 5)
            f.write(10, "!".toByteArray(), 0, 1)
            f.force(true)
            assertEquals(11, f.size())
            val bytes = ByteArray(20)
            assertEquals(11, f.read(0, bytes, 0, 20))
            assertContentEquals(byteArrayOf(104, 101, 108, 108, 111, 0, 0, 0, 0, 0, 33), bytes.copyOf(11))
            f.truncate(5)
            assertEquals(5, f.size())
        }
        assertFailsWith<FileAlreadyExistsException> { io.open(file, OpenMode.CREATE_NEW) }
        io.syncDirectory(file.parent)

        // A reader keeps its handle while the file is replaced by a rename and the old name is deleted.
        io.open(dir.resolve("a/b/y"), OpenMode.CREATE_NEW).use { it.write(0, "new".toByteArray(), 0, 3) }
        io.open(dir.resolve("a/b/z"), OpenMode.CREATE_NEW).close()
        io.open(file, OpenMode.READ).use { reader ->
            io.atomicRename(dir.resolve("a/b/y"), dir.resolve("a/b/w"))
            io.delete(dir.resolve("a/b/z"))
            val bytes = ByteArray(5)
            assertEquals(5, reader.read(0, bytes, 0, 5))
        }
        assertEquals(listOf("w", "x"), io.list(file.parent).map { it.fileName.toString() })
        assertEquals(emptyList(), io.list(dir.resolve("missing")))

        val lock = assertNotNull(io.tryLock(dir.resolve("LOCK")))
        assertNull(io.tryLock(dir.resolve("LOCK")))
        lock.close()
        io.tryLock(dir.resolve("LOCK"))!!.close()
    }

    @Test
    fun `a lock held in this JVM refuses every other attempt in it without opening the file`() = withTempDir { dir ->
        val opened = AtomicInteger()
        val counting = JdkFileSystemIo(openChannel = { path, options -> opened.incrementAndGet(); FileChannel.open(path, *options) })
        val lockFile = dir.resolve("LOCK")
        val first = assertNotNull(counting.tryLock(lockFile))
        assertEquals(1, opened.get())
        assertNull(counting.tryLock(lockFile), "the same instance")
        assertNull(counting.tryLock(dir.resolve("./LOCK")), "the same file by another spelling")
        assertEquals(1, opened.get(), "a refused attempt opens nothing, so closing it can't release the lock")
        assertNull(JdkFileSystemIo().tryLock(lockFile), "another instance")
        val link = dir.resolveSibling("${dir.fileName}-link")
        val linked = try {
            Files.createSymbolicLink(link, dir)
        } catch (_: IOException) {
            null
        } catch (_: UnsupportedOperationException) {
            null
        }
        try {
            // Windows creates symbolic links only with a privilege tests don't have.
            if (linked != null) assertNull(JdkFileSystemIo().tryLock(linked.resolve("LOCK")), "through a symbolic link to the directory")
        } finally {
            linked?.let(Files::delete)
        }
        first.close()
        val second = assertNotNull(JdkFileSystemIo().tryLock(lockFile), "released by the close")
        first.close()
        assertNull(counting.tryLock(lockFile), "a second close of the first lock doesn't release the second")
        second.close()
        assertNotNull(counting.tryLock(lockFile)).close()
    }

    @Test
    fun `a lock attempt that fails leaves the path free`() = withTempDir { dir ->
        val failing = JdkFileSystemIo(openChannel = { _, _ -> throw IOException("open") })
        assertEquals("open", assertFailsWith<IOException> { failing.tryLock(dir.resolve("LOCK")) }.message)
        assertFailsWith<IOException> { JdkFileSystemIo().tryLock(dir.resolve("missing/LOCK")) }
        JdkFileSystemIo().tryLock(dir.resolve("LOCK"))!!.close()
    }

    @Test
    fun `a store on disk rolls files under an open search, reopens, and locks its directory`() = withTempDir { dir ->
        val options = EngineOptions(
            CreationOptions(fragmentBytes = 256), StoreOptions(encoderBudgetBytes = 1024),
            smallInsertThreshold = 2048,
            log = LogOptions(laneFileBytes = 8192, controlFileBytes = 4096, preallocateBytes = 2048, writeBufferBytes = 4096),
            memtableBytes = 16L * 1024,
        )
        val expected = HashMap<Long, String>()
        fun doc(i: Int) = """{"all":true,"i":$i,"pad":[${(0 until i % 30).joinToString(",") { "\"${"p".repeat(it)}\"" }}]}"""
        Engine.open(dir, options, JdkFileSystemIo()).use { store ->
            assertFailsWith<StoreLockedException> { Engine.open(dir, options, JdkFileSystemIo()) }
            repeat(50) { i -> doc(i).let { expected[store.insert(it).raw] = it } }
            store.search(KeyValueQuery("all", JsonQueryValue.Bool(true), ResultMode.WHOLE_DOCUMENT, limit = 5)).use { result ->
                val first = result.nextPage()!!
                repeat(150) { i -> doc(i + 50).let { expected[store.insert(it).raw] = it } }
                var read = 0
                for (hit in first.hits + result.iterator().asSequence()) {
                    assertEquals(expected[hit.node.docId.raw], hit.readJsonAsString())
                    read++
                }
                assertEquals(50, read, "the open result reads its snapshot while files roll")
            }
        }
        assertTrue(Files.list(dir.resolve("data")).use { it.count() } > 5)
        assertTrue(Files.list(dir.resolve("index")).use { it.count() } > 2, "segments were flushed")
        Engine.open(dir, options, JdkFileSystemIo()).use { store ->
            assertEquals(expected, store.documents())
        }
    }

    /** Runs [block] with this thread's interrupt flag set, checks the flag is still set afterwards, then clears it. */
    private fun interrupted(block: () -> Unit) {
        Thread.currentThread().interrupt()
        try {
            block()
            assertTrue(Thread.currentThread().isInterrupted, "the interrupt is kept")
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `an interrupted caller reads, writes and syncs, keeps its interrupt, and leaves the file open for others`() = withTempDir { dir ->
        for (mmapReads in listOf(false, true)) {
            val io = JdkFileSystemIo(mmapReads)
            val file = dir.resolve("f-$mmapReads")
            io.open(file, OpenMode.CREATE_NEW).use { f ->
                interrupted {
                    f.write(0, "hello".toByteArray(), 0, 5)
                    f.force(true)
                    f.truncate(4)
                    assertEquals(4, f.size())
                    val bytes = ByteArray(4)
                    assertEquals(4, f.read(0, bytes, 0, 4))
                    assertContentEquals("hell".toByteArray(), bytes)
                    io.syncDirectory(dir)
                }
                var read = -1
                thread { read = f.read(0, ByteArray(4), 0, 4) }.join()
                assertEquals(4, read, "another thread still reads through the handle")
            }
            interrupted {
                io.open(file, OpenMode.READ).use { assertEquals(4, it.size()) }
                io.tryLock(dir.resolve("LOCK"))!!.close()
            }
        }
    }

    @Test
    fun `interrupts of the threads that share a handle don't fail their reads`() = withTempDir { dir ->
        val opened = AtomicInteger()
        // One channel, so that every open after the first is a reopen.
        val io = JdkFileSystemIo(concurrentReads = false, openChannel = { path, options -> opened.incrementAndGet(); FileChannel.open(path, *options) })
        val content = Random(1).nextBytes(1 shl 20)
        io.open(dir.resolve("f"), OpenMode.CREATE_NEW).use { it.write(0, content, 0, content.size) }
        io.open(dir.resolve("f"), OpenMode.READ).use { f ->
            val failure = AtomicReference<Throwable>()
            val stop = System.nanoTime() + 10_000_000_000L
            fun done() = failure.get() != null || opened.get() > 10 || System.nanoTime() > stop
            val readers = List(8) {
                thread {
                    val bytes = ByteArray(content.size)
                    try {
                        while (!done()) {
                            Thread.interrupted()
                            assertEquals(content.size, f.read(0, bytes, 0, bytes.size))
                            assertContentEquals(content, bytes)
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    }
                }
            }
            while (!done()) for (reader in readers) reader.interrupt()
            readers.forEach { it.join() }
            failure.get()?.let { throw it }
            assertTrue(opened.get() > 2, "an interrupt closed the channel during a read, and it was reopened")
        }
    }

    @Test
    fun `threads reading a file at once read through spare channels, which survive interrupts and close with the file`() = withTempDir { dir ->
        val channels = ConcurrentLinkedQueue<FileChannel>()
        val io = JdkFileSystemIo(concurrentReads = true, openChannel = { path, options -> FileChannel.open(path, *options).also { channels += it } })
        val content = Random(2).nextBytes(1 shl 20)
        io.open(dir.resolve("f"), OpenMode.CREATE_NEW).use { it.write(0, content, 0, content.size) }
        val f = io.open(dir.resolve("f"), OpenMode.READ)
        val bytes = ByteArray(content.size)
        repeat(3) { assertEquals(content.size, f.read(0, bytes, 0, bytes.size)) }
        assertEquals(2, channels.size, "one thread at a time reads through the one channel")

        val failure = AtomicReference<Throwable>()
        val stop = System.nanoTime() + 10_000_000_000L
        val reads = AtomicInteger()
        fun done() = failure.get() != null || (channels.size > 4 && reads.get() > 200) || System.nanoTime() > stop
        val readers = List(8) {
            thread {
                val mine = ByteArray(content.size)
                try {
                    while (!done()) {
                        Thread.interrupted()
                        assertEquals(content.size, f.read(0, mine, 0, mine.size))
                        assertContentEquals(content, mine)
                        reads.incrementAndGet()
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
        }
        while (!done()) for (reader in readers) reader.interrupt()
        readers.forEach { it.join() }
        failure.get()?.let { throw it }
        assertTrue(channels.size > 4, "threads that read at once opened spare channels: ${channels.size}")
        f.close()
        assertTrue(channels.none { it.isOpen }, "closing the file closes every channel it opened")
        assertFailsWith<ClosedChannelException> { f.read(0, bytes, 0, 1) }
        // JUnit runs only test methods that return nothing.
        Unit
    }

    @Test
    fun `an interrupted read of a deleted file goes on through the reserve`() = withTempDir { dir ->
        val file = dir.resolve("f")
        val content = Random(3).nextBytes(100_000)
        Files.write(file, content)
        val gone = AtomicBoolean()
        val channels = ConcurrentLinkedQueue<FileChannel>()
        val io = JdkFileSystemIo(concurrentReads = false, outlivesDelete = true, openChannel = { path, options ->
            if (gone.get()) throw NoSuchFileException(path.toString())
            FileChannel.open(path, *options).also { channels += it }
        })
        val f = io.open(file, OpenMode.READ)
        assertEquals(2, channels.size)
        gone.set(true)
        channels.first().close()
        val bytes = ByteArray(content.size)
        repeat(2) {
            interrupted { assertEquals(content.size, f.read(0, bytes, 0, bytes.size)) }
            assertContentEquals(content, bytes)
        }
        assertEquals(content.size.toLong(), f.size())
        f.close()
        assertTrue(channels.none { it.isOpen })
        assertFailsWith<ClosedChannelException> { f.read(0, bytes, 0, 1) }
        Unit
    }

    @Test
    fun `reads at once of a file that can't be opened again share its channel`() = withTempDir { dir ->
        val file = dir.resolve("f")
        val content = Random(4).nextBytes(1 shl 20)
        Files.write(file, content)
        val opened = AtomicInteger()
        val io = JdkFileSystemIo(concurrentReads = true, openChannel = { path, options ->
            if (opened.incrementAndGet() > 1) throw NoSuchFileException(path.toString())
            FileChannel.open(path, *options)
        })
        io.open(file, OpenMode.READ).use { f ->
            val failure = AtomicReference<Throwable>()
            val stop = System.nanoTime() + 10_000_000_000L
            List(8) {
                thread {
                    val bytes = ByteArray(content.size)
                    try {
                        while (failure.get() == null && opened.get() < 20 && System.nanoTime() < stop) {
                            assertEquals(content.size, f.read(0, bytes, 0, bytes.size))
                            assertContentEquals(content, bytes)
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    }
                }
            }.forEach { it.join() }
            failure.get()?.let { throw it }
            assertTrue(opened.get() > 1, "a read found the channel in use")
        }
    }

    @Test
    fun `a call that moved bytes before it was interrupted goes on after them`() = withTempDir { dir ->
        val content = Random(5).nextBytes(1000)
        val cut = AtomicBoolean(true)
        val io = JdkFileSystemIo(openChannel = { path, options -> CutOnce(FileChannel.open(path, *options), cut) })
        io.open(dir.resolve("f"), OpenMode.CREATE_NEW).use { f ->
            interrupted { f.write(7, content, 0, content.size) }
            assertFalse(cut.getAndSet(true), "the write was cut")
            val bytes = ByteArray(content.size)
            interrupted { assertEquals(content.size, f.read(7, bytes, 0, bytes.size)) }
            assertFalse(cut.get(), "the read was cut")
            assertContentEquals(content, bytes)
            assertEquals(1007, f.size())
        }
    }

    @Test
    fun `a lock another copy of the class holds is refused through one channel, which stays open`() = withTempDir { dir ->
        val lockFile = dir.resolve("LOCK")
        val channels = ConcurrentLinkedQueue<FileChannel>()
        val io = JdkFileSystemIo(openChannel = { path, options -> FileChannel.open(path, *options).also { channels += it } })
        if (io.isWindows) return@withTempDir
        // The JDK's table of locks is the JVM's, so a plain channel stands for the other copy.
        FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { other ->
            other.lock()
            repeat(3) { assertNull(io.tryLock(lockFile)) }
            assertEquals(1, channels.size, "every attempt uses the first one's channel")
            assertTrue(channels.single().isOpen, "closing it would release the other copy's lock")
        }
        assertNotNull(io.tryLock(lockFile)).close()
        assertEquals(1, channels.size)
        assertFalse(channels.single().isOpen)
    }

    @Test
    fun `a closed handle stays closed`() = withTempDir { dir ->
        val f = JdkFileSystemIo().open(dir.resolve("f"), OpenMode.CREATE_NEW)
        f.close()
        assertFailsWith<ClosedChannelException> { f.read(0, ByteArray(1), 0, 1) }
        assertFailsWith<ClosedChannelException> { f.force(false) }
        Unit
    }

    @Test
    fun `a closed mapped handle fails reads as a closed channel, and closes once`() = withTempDir { dir ->
        Files.write(dir.resolve("f"), ByteArray(100) { it.toByte() })
        val f = JdkFileSystemIo(mmapReads = true).open(dir.resolve("f"), OpenMode.READ)
        assertTrue(f.mapped)
        f.close()
        assertFailsWith<ClosedChannelException> { f.read(0, ByteArray(10), 0, 10) }
        f.close()
    }

    @Test
    fun `a mapped open that fails closes its channel`() = withTempDir { dir ->
        Files.write(dir.resolve("f"), byteArrayOf(1, 2, 3))
        var channel: FileChannel? = null
        val io = JdkFileSystemIo(mmapReads = true, openChannel = { path, options ->
            FailingSize(FileChannel.open(path, *options)).also { channel = it }
        })
        assertEquals("size", assertFailsWith<IOException> { io.open(dir.resolve("f"), OpenMode.READ) }.message)
        assertTrue(!channel!!.isOpen)
    }

    /** A channel whose next read or write, while [cut] is set, moves ten bytes and then ends as an interrupt ends it. */
    private class CutOnce(private val delegate: FileChannel, private val cut: AtomicBoolean) : FileChannel() {
        private fun cut(buffer: ByteBuffer, call: (ByteBuffer) -> Int): Int {
            if (!cut.getAndSet(false)) return call(buffer)
            val limit = buffer.limit()
            buffer.limit(buffer.position() + 10)
            call(buffer)
            buffer.limit(limit)
            close()
            Thread.currentThread().interrupt()
            throw ClosedByInterruptException()
        }

        override fun read(dst: ByteBuffer, position: Long): Int = cut(dst) { delegate.read(it, position) }
        override fun write(src: ByteBuffer, position: Long): Int = cut(src) { delegate.write(it, position) }
        override fun read(dst: ByteBuffer): Int = delegate.read(dst)
        override fun read(dsts: Array<ByteBuffer>, offset: Int, length: Int): Long = delegate.read(dsts, offset, length)
        override fun write(src: ByteBuffer): Int = delegate.write(src)
        override fun write(srcs: Array<ByteBuffer>, offset: Int, length: Int): Long = delegate.write(srcs, offset, length)
        override fun position(): Long = delegate.position()
        override fun position(newPosition: Long): FileChannel = delegate.position(newPosition)
        override fun size(): Long = delegate.size()
        override fun truncate(size: Long): FileChannel = delegate.truncate(size)
        override fun force(metaData: Boolean) = delegate.force(metaData)
        override fun transferTo(position: Long, count: Long, target: WritableByteChannel): Long = delegate.transferTo(position, count, target)
        override fun transferFrom(src: ReadableByteChannel, position: Long, count: Long): Long = delegate.transferFrom(src, position, count)
        override fun map(mode: MapMode, position: Long, size: Long): MappedByteBuffer = delegate.map(mode, position, size)
        override fun lock(position: Long, size: Long, shared: Boolean): FileLock = delegate.lock(position, size, shared)
        override fun tryLock(position: Long, size: Long, shared: Boolean): FileLock? = delegate.tryLock(position, size, shared)
        override fun implCloseChannel() = delegate.close()
    }

    /** A channel whose `size()` fails. */
    private class FailingSize(private val delegate: FileChannel) : FileChannel() {
        override fun read(dst: ByteBuffer): Int = delegate.read(dst)
        override fun read(dsts: Array<out ByteBuffer>, offset: Int, length: Int): Long = delegate.read(dsts, offset, length)
        override fun write(src: ByteBuffer): Int = delegate.write(src)
        override fun write(srcs: Array<out ByteBuffer>, offset: Int, length: Int): Long = delegate.write(srcs, offset, length)
        override fun position(): Long = delegate.position()
        override fun position(newPosition: Long): FileChannel = apply { delegate.position(newPosition) }
        override fun size(): Long = throw IOException("size")
        override fun truncate(size: Long): FileChannel = apply { delegate.truncate(size) }
        override fun force(metaData: Boolean) = delegate.force(metaData)
        override fun transferTo(position: Long, count: Long, target: WritableByteChannel): Long = delegate.transferTo(position, count, target)
        override fun transferFrom(src: ReadableByteChannel, position: Long, count: Long): Long = delegate.transferFrom(src, position, count)
        override fun read(dst: ByteBuffer, position: Long): Int = delegate.read(dst, position)
        override fun write(src: ByteBuffer, position: Long): Int = delegate.write(src, position)
        override fun map(mode: MapMode, position: Long, size: Long): MappedByteBuffer = delegate.map(mode, position, size)
        override fun lock(position: Long, size: Long, shared: Boolean): FileLock = delegate.lock(position, size, shared)
        override fun tryLock(position: Long, size: Long, shared: Boolean): FileLock? = delegate.tryLock(position, size, shared)
        override fun implCloseChannel() = delegate.close()
    }
}
