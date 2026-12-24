package app.oreshkov.delva.internal.engine

import app.oreshkov.delva.CompareOperand
import app.oreshkov.delva.CorruptionException
import app.oreshkov.delva.CreationOptions
import app.oreshkov.delva.DocId
import app.oreshkov.delva.DocumentKeyQuery
import app.oreshkov.delva.Durability
import app.oreshkov.delva.JsonQueryValue
import app.oreshkov.delva.JsonStore
import app.oreshkov.delva.KeyValueQuery
import app.oreshkov.delva.NodeRef
import app.oreshkov.delva.ResultMode
import app.oreshkov.delva.StoreClosedException
import app.oreshkov.delva.StoreNotFoundException
import app.oreshkov.delva.StoreOptions
import app.oreshkov.delva.internal.io.FileIo
import app.oreshkov.delva.internal.io.FileSystemIo
import app.oreshkov.delva.internal.io.OpenMode
import app.oreshkov.delva.internal.io.SimulatedFileSystemIo
import app.oreshkov.delva.internal.io.SimulatedFileSystemIo.Platform
import app.oreshkov.delva.internal.log.FragmentView
import app.oreshkov.delva.internal.log.LogFiles
import app.oreshkov.delva.internal.log.LogFormat
import app.oreshkov.delva.internal.log.LogOptions
import app.oreshkov.delva.internal.log.ManifestStore
import app.oreshkov.delva.internal.store.LogFragmentStore
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A secondary beside a writer process on one simulated disk: it reads what the writer acknowledged, catches up on
 * refresh across flushes, a reset and a writer that moves on mid-refresh, keeps every result on the state it
 * started on, verifies clean, and never changes the store.
 */
class SecondaryEngineTest {
    private val dir = TestEngines.DIR

    private fun options(
        memtableBytes: Long? = null,
        log: LogOptions = TestEngines.LOG,
        compression: Int = 0,
        smallInsertThreshold: Long = 1024,
    ) = SecondaryFixtures.options(memtableBytes = memtableBytes, log = log, compression = compression, smallInsertThreshold = smallInsertThreshold)

    private fun secondary(fs: SimulatedFileSystemIo, options: EngineOptions): SecondaryEngine = SecondaryFixtures.secondary(fs, options)

    private fun doc(random: Random, i: Int, big: Boolean = false): String = SecondaryFixtures.doc(random, i, big)

    @Test
    fun `a secondary reads what the writer acknowledged and catches up on refresh`() {
        for (platform in Platform.entries) {
            val fs = SimulatedFileSystemIo(platform)
            val options = options()
            Engine.open(dir, options, fs).use { writer ->
                val random = Random(1)
                val first = (0 until 3).map { writer.insert(doc(random, it), mapOf("$" to "Root")) }
                secondary(fs, options).use { secondary ->
                    assertEquals(writer.documents(), secondary.documents(), "$platform")
                    assertEquals(first.map { NodeRef(it, 0) }, secondary.typed("Root"))
                    assertTrue(secondary.info().secondary)
                    assertFalse(writer.info().secondary)

                    writer.insert(doc(random, 3))
                    writer.delete(first[0])
                    writer.assignType(NodeRef(first[1], 0), "Other")
                    assertEquals(3, secondary.documents().size, "$platform: unchanged until refreshed")
                    assertTrue(secondary.refresh())
                    assertEquals(writer.documents(), secondary.documents(), "$platform")
                    assertEquals(listOf(NodeRef(first[2], 0)), secondary.typed("Root"))
                    assertEquals("Other", secondary.typeOf(NodeRef(first[1], 0)))
                    assertEquals(writer.info().approximateDocumentCount, secondary.info().approximateDocumentCount)
                    assertFalse(secondary.refresh(), "$platform: nothing new")
                    assertEquals(StoreLock.currentProcess(), secondary.writer(), "$platform: the writer's record")
                    assertEquals(0, secondary.refusedCalls)
                }
            }
            secondary(fs, options()).use { assertEquals(null, it.writer(), "$platform: no writer") }
        }
    }

    @Test
    fun `results keep the state they started on across refreshes and new epochs`() {
        val fs = SimulatedFileSystemIo(Platform.WINDOWS_LEGACY)
        val options = options()
        Engine.open(dir, options, fs).use { writer ->
            val random = Random(2)
            val before = (0 until 4).map { writer.insert(doc(random, it)) }
            secondary(fs, options).use { secondary ->
                val query = KeyValueQuery("all", JsonQueryValue.Bool(true), ResultMode.WHOLE_DOCUMENT, limit = 1)
                val pinned = secondary.search(query)
                val firstPage = pinned.nextPage()!!
                writer.insert(doc(random, 4))
                writer.delete(before[3])
                assertTrue(secondary.refresh())
                // A flush: the next refresh opens a new epoch from the new MANIFEST.
                writer.flush()
                writer.insert(doc(random, 5))
                assertTrue(secondary.refresh())
                val epochs = secondary.epochsOpened
                assertTrue(epochs >= 2, "a flush opens a new epoch: $epochs")
                val rest = generateSequence { pinned.nextPage() }.flatMap { it.hits }.map { it.node.docId }.toList()
                assertEquals(before, firstPage.hits.map { it.node.docId } + rest, "the pinned result reads the state it started on")
                pinned.close()
                assertEquals(writer.documents(), secondary.documents())
                assertEquals(emptyList(), secondary.verify().issues)
            }
        }
    }

    @Test
    fun `the secondary never writes, and never opens CURRENT or the lock files`() {
        val fs = SimulatedFileSystemIo(Platform.WINDOWS_POSIX)
        val options = options()
        val opened = Collections.synchronizedList(ArrayList<Path>())
        Engine.open(dir, options, fs).use { writer ->
            val random = Random(3)
            repeat(20) { writer.insert(doc(random, it, big = it % 5 == 0), mapOf("$" to "Root")) }
            writer.flush()
            val recording = Recording(fs.process(), opened)
            SecondaryEngine.open(dir, recording, SimulatedFileSystemIo()) { EngineOptions(it, options.store) }.use { secondary ->
                repeat(5) { writer.insert(doc(random, 20 + it)) }
                secondary.refresh()
                // A comparison with a JSON operand spills to the secondary's scratch disk, never to the store.
                assertTrue(secondary.isEqual(CompareOperand.Json("[1]"), CompareOperand.Json("[1]")))
                assertEquals(emptyList(), secondary.verify().issues)
                assertEquals(0, secondary.refusedCalls)
            }
        }
        val forbidden = setOf(ManifestStore.CURRENT, LogFiles.LOCK_FILE, StoreLock.OWNER_FILE)
        assertEquals(emptyList(), opened.filter { it.fileName.toString() in forbidden })
        assertTrue(opened.none { it.startsWith(dir.resolve(LogFiles.TMP_DIR)) })
    }

    @Test
    fun `a store without a writer, and a directory without a store`() {
        val fs = SimulatedFileSystemIo()
        assertFailsWith<StoreNotFoundException> { secondary(fs, options()) }
        fs.createDirectories(dir)
        assertFailsWith<StoreNotFoundException> { secondary(fs, options()) }
        val options = options()
        val random = Random(4)
        Engine.open(dir, options, fs).use { writer -> repeat(5) { writer.insert(doc(random, it)) } }
        val files = fs.files().map { it to fs.bytes(it).contentHashCode() }
        val expected = Engine.open(dir, options, fs.process()).use { it.documents() }
        val after = fs.files().map { it to fs.bytes(it).contentHashCode() }
        secondary(fs, options).use { secondary ->
            assertEquals(expected, secondary.documents())
            assertFalse(secondary.refresh())
        }
        assertEquals(after, fs.files().map { it to fs.bytes(it).contentHashCode() }, "a secondary changes nothing")
        assertTrue(files.isNotEmpty())
    }

    @Test
    fun `a reset while a secondary is open shows the empty store after the next refresh`() {
        for (platform in Platform.entries) {
            val fs = SimulatedFileSystemIo(platform)
            val options = options()
            val random = Random(5)
            Engine.open(dir, options, fs).use { writer -> repeat(6) { writer.insert(doc(random, it), mapOf("$" to "Root")) } }
            secondary(fs, options).use { secondary ->
                val old = secondary.documents()
                val pinned = secondary.search(KeyValueQuery("all", JsonQueryValue.Bool(true), ResultMode.WHOLE_DOCUMENT, limit = 100))
                JsonStore.reset(dir, fs)
                assertTrue(secondary.refresh(), "$platform")
                assertEquals(emptyMap(), secondary.documents(), "$platform")
                assertEquals(emptyList(), secondary.typed("Root"), "$platform")
                assertEquals(old.keys, pinned.iterator().asSequence().map { it.node.docId.raw }.toSet(), "$platform: the result keeps its state")
                pinned.close()
                Engine.open(dir, options, fs).use { writer ->
                    assertEquals(DocId(1), writer.insert(doc(random, 100)))
                    assertTrue(secondary.refresh())
                    assertEquals(writer.documents(), secondary.documents(), "$platform")
                }
                assertEquals(emptyList(), secondary.verify().issues, "$platform")
            }
        }
    }

    /**
     * A reset restarts compression dictionary ids at 1, and the writer then trains dictionaries of other content under
     * the same ids: the secondary reads the documents written after the reset with those, and a result opened before it
     * with the dictionaries its documents were written with.
     */
    @Test
    fun `a secondary open across a reset reads with the dictionaries trained after it`() {
        for (platform in Platform.entries) {
            val fs = SimulatedFileSystemIo(platform)
            val options = options(compression = 2)
            val random = Random(10)
            var i = 0
            // Inserts until the writer adopted a dictionary, then documents compressed with it.
            fun fill(writer: Engine, doc: (Int) -> String) {
                while (writer.codecs.dictionaryCount == 0) writer.insert(doc(i++))
                repeat(10) { writer.insert(doc(i++)) }
            }
            val before = Engine.open(dir, options, fs).use { writer ->
                fill(writer) { doc(random, it) }
                writer.documents()
            }
            secondary(fs, options).use { secondary ->
                assertEquals(before, secondary.documents(), "$platform")
                val pinned = secondary.search(KeyValueQuery("all", JsonQueryValue.Bool(true), ResultMode.WHOLE_DOCUMENT, limit = 10_000))
                JsonStore.reset(dir, fs)
                Engine.open(dir, options, fs).use { writer ->
                    fill(writer) { n -> """{"all":true,"word":"${listOf("alpha", "beta", "gamma", "delta").random(random).repeat(random.nextInt(4, 30))}","n":$n}""" }
                    assertTrue(writer.codecs.dictionary(1) != null, "$platform: dictionary 1 again")
                    assertTrue(secondary.refresh(), "$platform")
                    assertEquals(writer.documents(), secondary.documents(), "$platform: read with the new dictionaries")
                }
                assertEquals(before, pinned.iterator().asSequence().associate { it.node.docId.raw to it.readJsonAsString(Int.MAX_VALUE) }, "$platform: the result keeps its dictionaries")
                pinned.close()
                assertEquals(emptyList(), secondary.verify().issues, "$platform")
            }
        }
    }

    /**
     * A writer killed after its MANIFEST was renamed into place, before `CURRENT` named it: the secondary reads that
     * MANIFEST and its segments, and recovery goes back to the one before. The segments' file numbers must not name other
     * files later, or the secondary would read the new ones through what it read of the old ones.
     */
    @Test
    fun `file numbers a MANIFEST that CURRENT never named used aren't used again`() {
        for (platform in Platform.entries) {
            val fs = SimulatedFileSystemIo(platform)
            val options = options()
            val random = Random(9)
            val process = fs.process()
            var killed = false
            val io = object : FileSystemIo by process {
                override fun atomicRename(from: Path, to: Path) {
                    if (killed && to.fileName.toString() == ManifestStore.CURRENT) throw IOException("killed")
                    process.atomicRename(from, to)
                }
            }
            val writer = Engine.open(dir, options, io)
            repeat(4) { writer.insert(doc(random, it)) }
            writer.flush()
            secondary(fs, options).use { secondary ->
                repeat(4) { writer.insert(doc(random, 10 + it)) }
                killed = true
                assertTrue(runCatching { writer.flush() }.isFailure, "$platform: the kill")
                process.exit()
                runCatching { writer.close() }
                assertTrue(secondary.refresh())
                assertEquals(8, secondary.documents().size, "$platform: the MANIFEST CURRENT never named")
                Engine.open(dir, options, fs.process()).use { recovered ->
                    repeat(4) { recovered.insert(doc(random, 20 + it)) }
                    recovered.flush()
                    assertTrue(secondary.refresh())
                    assertEquals(recovered.documents(), secondary.documents(), "$platform")
                    assertEquals(emptyList(), secondary.verify().issues, "$platform")
                }
            }
        }
    }

    /**
     * A secondary can't know which inserts the writer has in flight: one that started first and commits after a later
     * one has a lower docId than documents the secondary already shows. Results opened before its COMMIT is replayed
     * never see it.
     */
    @Test
    fun `a document committed after a refresh stays out of results opened before, whatever its docId`() {
        val fs = SimulatedFileSystemIo()
        val options = options()
        Engine.open(dir, options, fs).use { writer ->
            writer.insert("""{"all":true,"n":0}""")
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            // Blocks halfway through its document, after it took its docId.
            val slow = object : InputStream() {
                private val bytes = """{"all":true,"n":1}""".toByteArray()
                private var at = 0

                override fun read(): Int {
                    if (at == 4) {
                        started.countDown()
                        release.await()
                    }
                    return if (at < bytes.size) bytes[at++].toInt() else -1
                }
            }
            val early = thread { writer.insert(slow) }
            started.await()
            val later = writer.insert("""{"all":true,"n":2}""")
            secondary(fs, options).use { secondary ->
                val query = KeyValueQuery("all", JsonQueryValue.Bool(true), ResultMode.WHOLE_DOCUMENT, limit = 100)
                val pinned = secondary.search(query)
                val count = secondary.count(query)
                release.countDown()
                early.join()
                assertTrue(secondary.refresh())
                val earlyDocId = writer.documents().keys.single { it != 1L && it != later.raw }
                assertTrue(earlyDocId < later.raw, "the slow insert took the lower docId")
                assertEquals(listOf(1L, later.raw), pinned.iterator().asSequence().map { it.node.docId.raw }.toList(), "pinned before its COMMIT")
                assertEquals(2, count)
                assertEquals(writer.documents(), secondary.documents())
                pinned.close()
            }
        }
    }

    /**
     * The writer moves on between the secondary's look at the directory and its replay: it adopts a compression
     * dictionary the secondary hasn't loaded and uses it, or relocates fragments into a GC-lane file a MANIFEST the
     * secondary hasn't read lists. The replay stops at the first record that needs what it doesn't know, rather than
     * taking the record for damage, and the refresh reads on once it knows.
     */
    @Test
    fun `a refresh that falls behind the writer's dictionaries and lane files reads on once it knows them`() {
        for (platform in Platform.entries) {
            val fs = SimulatedFileSystemIo(platform)
            // No flush and no new lane file in the first part: its replay must stop at the dictionary, and nothing indexes again.
            val options = options(memtableBytes = 1L shl 20, compression = 2, smallInsertThreshold = 1L shl 20, log = LogOptions(laneFileBytes = 64L shl 10, controlFileBytes = 64L shl 10, preallocateBytes = 0, writeBufferBytes = 4096))
            Engine.open(dir, options, fs).use { writer ->
                val random = Random(8)
                var i = 0
                repeat(10) { writer.insert(doc(random, i++)) }
                var hook: (() -> Unit)? = null
                val hooked = object : FileSystemIo by fs.process() {}.let { base ->
                    object : FileSystemIo by base {
                        override fun list(dir: Path): List<Path> = base.list(dir).also {
                            if (dir.fileName.toString() == LogFiles.DICTIONARY_DIR) hook?.also { hook = null }?.invoke()
                        }
                    }
                }
                SecondaryEngine.open(dir, hooked, SimulatedFileSystemIo()) { EngineOptions(it, options.store) }.use { secondary ->
                    val dictionaries = writer.codecs.dictionaryCount
                    hook = {
                        // Enough payload to train and adopt a dictionary, then documents that use it.
                        while (writer.codecs.dictionaryCount == dictionaries) writer.insert(doc(random, i++))
                        repeat(5) { writer.insert(doc(random, i++)) }
                    }
                    secondary.refresh()
                    assertTrue(writer.codecs.dictionaryCount > dictionaries, "$platform: a dictionary was adopted")
                    assertEquals(writer.documents(), secondary.documents(), "$platform")
                    assertEquals(writer.itemHits(), secondary.itemHits(), "$platform: every fragment indexed")
                    assertEquals(0, secondary.stats.damagedRelocatedRecords, "$platform")

                    repeat(300) { writer.insert(doc(random, i++)) }
                    val live = writer.documents().keys.toList()
                    writer.deleteAll(live.drop(3).map(::DocId))
                    writer.flush()
                    secondary.refresh()
                    var retired = 0
                    hook = { retired = writer.reclaim() }
                    val epochs = secondary.epochsOpened
                    secondary.refresh()
                    assertTrue(retired > 0, "$platform: lane files were reclaimed")
                    assertEquals(epochs, secondary.epochsOpened, "$platform: the replay waited for the GC-lane file, it didn't start over")
                    assertEquals(writer.documents(), secondary.documents(), "$platform")
                    assertEquals(writer.itemHits(), secondary.itemHits(), "$platform: every fragment indexed")
                    assertEquals(emptyList(), secondary.verify().issues, "$platform")
                    assertEquals(0, secondary.refusedCalls)
                }
            }
        }
    }

    @Test
    fun `closing the secondary ends its results`() {
        val fs = SimulatedFileSystemIo()
        val options = options()
        Engine.open(dir, options, fs).use { writer -> writer.insert(doc(Random(6), 0)) }
        val secondary = secondary(fs, options)
        val result = secondary.search(KeyValueQuery("all", JsonQueryValue.Bool(true)))
        secondary.close()
        assertFailsWith<StoreClosedException> { result.nextPage() }
        assertFailsWith<StoreClosedException> { secondary.refresh() }
        result.close()
    }

    /**
     * A newer MANIFEST with the same indexes records that the writer synced more of the control log: the secondary
     * adopts it, and a control log that ends below its `lastLsn` is damage, not a write in progress.
     */
    @Test
    fun `a secondary reports damage to records a MANIFEST it adopted says were durable`() {
        val fs = SimulatedFileSystemIo()
        val options = options(log = LogOptions(laneFileBytes = 1L shl 20, controlFileBytes = 1L shl 20, preallocateBytes = 0, writeBufferBytes = 4096))
        val random = Random(12)
        Engine.open(dir, options, fs).use { writer ->
            repeat(3) { writer.insert(doc(random, it)) }
            secondary(fs, options).use { secondary ->
                val control = fs.files().single { it.startsWith(dir.resolve(LogFiles.CONTROL_DIR)) }
                val read = fs.bytes(control).size.toLong()
                repeat(3) { writer.insert(doc(random, 3 + it)) }
                // The same indexes, and the inserts above as durable.
                writer.files.writeManifest()
                // Damage the first record after what the secondary read; records are aligned, so it starts in this range.
                for (at in read until read + LogFormat.ALIGNMENT) fs.flipBit(control, at, 0)
                assertFailsWith<CorruptionException> { secondary.refresh() }
            }
        }
    }

    @Test
    fun `a refresh that finds only new files, and nothing new in them, says so`() {
        val fs = SimulatedFileSystemIo()
        val options = options()
        val random = Random(14)
        Engine.open(dir, options, fs).use { writer ->
            repeat(4) { writer.insert(doc(random, it)) }
            writer.flush()
            repeat(4) { writer.insert(doc(random, 4 + it)) }
            secondary(fs, options).use { secondary ->
                writer.flush()
                assertFalse(secondary.refresh(), "a flush")
                assertTrue(writer.compact() > 0)
                assertFalse(secondary.refresh(), "a compaction")
                assertEquals(writer.documents(), secondary.documents())
                writer.insert(doc(random, 8))
                assertTrue(secondary.refresh())
                assertFalse(secondary.refresh())
            }
        }
    }

    @Test
    fun `a refresh that fails on one of several new files leaves the next one a whole view`() {
        // One insert that fills several files: its COMMIT comes after the MANIFESTs that list them, so one that names a
        // file the secondary doesn't know would be taken for unfinished.
        for (failAt in generateSequence(1) { it + 1 }) {
            val random = Random(failAt)
            val fs = SimulatedFileSystemIo()
            var failed = false
            val options = options(log = SecondaryFixtures.SMALL_LOG)
            Engine.open(dir, options, fs).use { writer ->
                writer.insert(doc(random, 0))
                var remaining = -1
                val failing = object : FileSystemIo by fs.process() {
                    private val process = fs.process()

                    override fun open(path: Path, mode: OpenMode): FileIo {
                        val directory = path.parent.fileName.toString()
                        if ((directory == LogFiles.DATA_DIR || directory == LogFiles.CONTROL_DIR) && remaining > 0 && --remaining == 0) {
                            failed = true
                            throw IOException("Too many open files")
                        }
                        return process.open(path, mode)
                    }
                }
                SecondaryEngine.open(dir, failing, SimulatedFileSystemIo()) { creation -> EngineOptions(creation, options.store) }.use { secondary ->
                    writer.insert("""{"all":true,"items":[${(1..4000).joinToString(",") { random.nextLong().toString() }}]}""")
                    remaining = failAt
                    try {
                        secondary.refresh()
                    } catch (e: IOException) {
                        assertEquals("Too many open files", generateSequence<Throwable>(e) { it.cause }.last().message)
                    }
                    remaining = -1
                    secondary.refresh()
                    assertEquals(writer.documents(), secondary.documents(), "failed at file $failAt")
                    assertTrue(secondary.verify().intact)
                }
            }
            if (!failed) {
                assertTrue(failAt > 4, "the insert filled ${failAt - 1} files")
                break
            }
        }
    }

    @Test
    fun `an error reading every MANIFEST reaches the caller, not a missing store`() {
        val fs = SimulatedFileSystemIo()
        Engine.open(dir, options(), fs).use { it.insert(doc(Random(1), 0)) }
        val process = fs.process()
        val failing = object : FileSystemIo by process {
            override fun open(path: Path, mode: OpenMode): FileIo =
                if (path.fileName.toString().startsWith("MANIFEST")) throw IOException("Permission denied") else process.open(path, mode)
        }
        val e = assertFailsWith<IOException> { SecondaryEngine.open(dir, failing, SimulatedFileSystemIo()) { creation -> EngineOptions(creation) } }
        assertEquals("Permission denied", e.cause?.message)
    }

    /** A long-lived secondary keeps open only the segments of the epochs still read, not every segment it ever saw. */
    @Test
    fun `a secondary following flushes and compactions keeps only the segments it reads open`() {
        val fs = SimulatedFileSystemIo(Platform.LINUX)
        val options = options()
        val random = Random(13)
        var i = 0
        Engine.open(dir, options, fs).use { writer ->
            writer.insert(doc(random, i++))
            writer.flush()
            secondary(fs, options).use { secondary ->
                repeat(16) { round ->
                    repeat(3) { writer.insert(doc(random, i++)) }
                    writer.flush()
                    if (round % 4 == 3) assertTrue(writer.compact() > 0, "round $round: a compaction")
                    assertTrue(secondary.refresh())
                    val segments = fs.files().count { it.startsWith(dir.resolve(LogFiles.INDEX_DIR)) && LogFiles.parseSegment(it.fileName.toString()) != null }
                    assertEquals(segments, secondary.openSegments, "round $round: the segments of the store")
                }
                assertEquals(writer.documents(), secondary.documents())
            }
        }
    }

    /** A read that started before the secondary closed and reaches a lane file after: the store closed, nothing is damaged. */
    @Test
    fun `closing the secondary during a read ends the read`() {
        val fs = SimulatedFileSystemIo()
        val options = options()
        val docId = Engine.open(dir, options, fs).use { writer -> writer.insert(doc(Random(11), 0, big = true)) }
        val secondary = secondary(fs, options)
        val (_, version) = secondary.openView()
        val fragments = secondary.fragmentsOf(version) as LogFragmentStore
        val entries = fragments.index.range(docId.raw, 0, 0, Long.MAX_VALUE).toList()
        assertTrue(entries.size >= 2, "a document of several fragments: ${entries.size}")
        val view = FragmentView()
        assertTrue(entries[0].let { fragments.find(it.docId, it.pre, it.kind, it.seq, view) })
        secondary.close()
        assertFailsWith<StoreClosedException> { entries[1].let { fragments.find(it.docId, it.pre, it.kind, it.seq, view) } }
        version.release()
    }

    /** Records the files opened through [fs]. */
    private class Recording(private val fs: FileSystemIo, private val opened: MutableList<Path>) : FileSystemIo by fs {
        override fun open(path: Path, mode: OpenMode): FileIo {
            opened.add(path.normalize())
            return fs.open(path, mode)
        }
    }
}
