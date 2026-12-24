package app.oreshkov.delva.internal.facade

import app.oreshkov.delva.CompareOperand
import app.oreshkov.delva.CreationOptions
import app.oreshkov.delva.DocId
import app.oreshkov.delva.JsonStore
import app.oreshkov.delva.NodeRef
import app.oreshkov.delva.StoreOptions
import app.oreshkov.delva.internal.engine.EngineOptions
import app.oreshkov.delva.internal.engine.TestEngines
import app.oreshkov.delva.internal.io.SimulatedFileSystemIo
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Streams with nothing to give hold up only calls that read a stream themselves. */
class StalledStreamsTest {
    /** Gives nothing until [release] opens, then [json]. */
    private class Stalled(json: String, private val reading: CountDownLatch, private val release: CountDownLatch) : InputStream() {
        private val bytes = json.byteInputStream()
        private var waited = false

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (!waited) {
                waited = true
                reading.countDown()
                release.await()
            }
            return bytes.read(b, off, len)
        }
    }

    @Test
    fun `reads and writes of strings go on while every thread for streams waits`() {
        val options = EngineOptions(CreationOptions(documentKey = "$.id"), StoreOptions(ioParallelism = THREADS), log = TestEngines.LOG)
        JsonStore.open(TestEngines.DIR, options, SimulatedFileSystemIo()).use { store ->
            val reading = CountDownLatch(THREADS)
            val release = CountDownLatch(1)
            runBlocking {
                val first = store.insert("""{"id":"a"}""")
                // More of them than threads: an insert, and comparisons, whose stream is read the same way.
                val inserts = List(THREADS) { i -> async(Dispatchers.Default) { store.insert(Stalled("""{"id":"s$i"}""", reading, release)) } }
                val compared = async(Dispatchers.Default) {
                    store.isEqual(CompareOperand.Stored(NodeRef(first, 0)), CompareOperand.JsonStream(Stalled("""{"id":"a"}""", reading, release)))
                }
                try {
                    assertTrue(reading.await(10, TimeUnit.SECONDS), "every thread for streams waits")
                    withTimeout(10_000) {
                        val second = store.insert("""{"id":"b"}""")
                        assertEquals(second, store.get("b"))
                        store.delete(second)
                    }
                } finally {
                    release.countDown()
                }
                assertEquals(THREADS, inserts.awaitAll().map(DocId::raw).distinct().size)
                assertTrue(compared.await())
                assertNotNull(store.get("s0"))
            }
        }
    }

    private companion object {
        const val THREADS = 2
    }
}
