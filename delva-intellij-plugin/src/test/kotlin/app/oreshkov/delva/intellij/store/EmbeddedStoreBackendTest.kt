package app.oreshkov.delva.intellij.store

import app.oreshkov.delva.CreationOptions
import app.oreshkov.delva.ExperimentalDelvaApi
import app.oreshkov.delva.JsonStore
import app.oreshkov.delva.SecondaryJsonStore
import app.oreshkov.delva.StoreClosedException
import app.oreshkov.delva.VectorField
import app.oreshkov.delva.VectorMetric
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.CRC32C
import kotlin.io.path.inputStream
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.random.Random
import kotlin.time.measureTime

class EmbeddedStoreBackendTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val backend = EmbeddedStoreBackend()

    @After
    fun closeBackend() = backend.close()

    @Test
    fun `reads a store beside its open writer and catches up with later inserts`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        JsonStore.create(dir).use { writer ->
            writer.insert("""{"item": {"name": "a", "qty": 1}}""")
            writer.insert("""{"item": {"name": "b", "qty": 5}}""")

            val query = path("$..[?@.qty > 2].name")
            val first = backend.search(dir, query, after = null, limit = 10)
            assertEquals(listOf("\"b\""), first.hits.map { it.preview })
            assertNull(first.next)

            writer.insert("""{"item": {"name": "c", "qty": 9}}""")
            val second = backend.search(dir, query, after = null, limit = 10)
            assertEquals(listOf("\"b\"", "\"c\""), second.hits.map { it.preview })

            val info = backend.info(dir)
            assertEquals(3, info.documents)
            assertNotNull("the open writer is named", info.writer)
        }
    }

    @Test
    fun `pages hits and ends on the last page`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        JsonStore.create(dir).use { writer -> repeat(5) { writer.insert("""{"n": $it}""") } }

        val query = path("$.n")
        val first = backend.search(dir, query, after = null, limit = 3)
        val second = backend.search(dir, query, first.next, limit = 2)
        assertEquals(listOf("0", "1", "2", "3", "4"), (first.hits + second.hits).map { it.preview })
        assertNull("a page that ends with the last hit is the last", second.next)
        assertEquals("$['n']", first.hits[0].path)
        assertTrue(first.hits.all { it.nodePre > 0 && !it.previewCut })
    }

    @Test
    fun `searches the documents a filter accepts, and gives whole documents`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        val ids = JsonStore.create(dir).use { writer ->
            listOf(
                writer.insert("""{"kind": "order", "items": [{"sku": "a"}, {"sku": "b"}]}"""),
                writer.insert("""{"kind": "quote", "items": [{"sku": "c"}]}"""),
            ).map { it.raw }
        }

        val nodes = backend.search(dir, path("$..sku", where = "@.kind == 'order'"), after = null, limit = 10)
        assertEquals(listOf("\"a\"", "\"b\""), nodes.hits.map { it.preview })

        val documents = backend.search(dir, path("$..sku", wholeDocuments = true), after = null, limit = 10)
        assertEquals(ids, documents.hits.map { it.docId })
        assertEquals(listOf(0L, 0L), documents.hits.map { it.nodePre })
        assertEquals(listOf("$", "$"), documents.hits.map { it.path })
    }

    @Test
    fun `searches by key and value, as JSON or as text`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        JsonStore.create(dir).use { writer ->
            writer.insert("""{"order": {"sku": "B2", "qty": 3}}""")
            writer.insert("""{"order": {"sku": "3", "qty": 1}}""")
        }

        val asJson = backend.search(dir, StoreQuery.ByKeyValue("qty", "3", valueIsText = false, wholeDocuments = false), null, 10)
        assertEquals(listOf("""{"sku":"B2","qty":3}"""), asJson.hits.map { it.preview })
        assertEquals("$['order']", asJson.hits.single().path)

        val asText = backend.search(dir, StoreQuery.ByKeyValue("sku", "3", valueIsText = true, wholeDocuments = true), null, 10)
        assertEquals("""{"order":{"sku":"3","qty":1}}""", asText.hits.single().preview)
    }

    @Test
    fun `explains a value that isn't JSON and a search that would read every document`() {
        val dir = temp.newFolder("store").toPath()
        runBlocking { JsonStore.create(dir).use { writer -> writer.insert("""{"sku": "B2"}""") } }

        val notJson = assertThrows(StoreAccessException::class.java) {
            runBlocking { backend.search(dir, StoreQuery.ByKeyValue("sku", "B2", valueIsText = false, wholeDocuments = true), null, 10) }
        }
        assertEquals("The value B2 is not JSON. Tick Text to search for it as a string.", notJson.message)

        val scan = assertThrows(StoreAccessException::class.java) {
            runBlocking { backend.search(dir, path("$..sku", scan = false), null, 10) }
        }
        assertTrue(scan.message, scan.message!!.startsWith("No index term narrows this query"))
    }

    @Test
    fun `a stopped search stops reading, though its next hit is many documents away`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        // Documents the query walks node by node, none of which has a hit.
        val document = (0 until 2000).joinToString(",", """{"items": [""", "]}") { """{"id": $it, "tags": ["a", "b"]}""" }
        JsonStore.create(dir).use { writer -> repeat(400) { writer.insert(document) } }
        val query = path("$..missing")

        // Twice, so the second run measures a store that is open and read before.
        repeat(2) { assertEquals(emptyList<StoreHit>(), backend.search(dir, query, after = null, limit = 10).hits) }
        val whole = measureTime { backend.search(dir, query, after = null, limit = 10) }
        val search = launch(Dispatchers.Default) { backend.search(dir, query, after = null, limit = 10) }
        delay(whole / 10)
        val stopping = measureTime { search.cancelAndJoin() }
        assertTrue("a search of $whole took $stopping to stop", stopping < whole / 4)
    }

    @Test
    fun `explains how a search finds its documents`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        JsonStore.create(dir).close()

        val scan = backend.explain(dir, path("$..sku"))
        assertEquals(SearchPlan(fullScan = true, terms = null, within = null), scan)

        val narrowed = backend.explain(dir, path("$.orders[?@.sku == 'B2']", where = "@.kind == 'order'"))
        assertFalse(narrowed.fullScan)
        assertTrue(narrowed.terms!!, "'sku' == 'B2'" in narrowed.terms && "'kind' == 'order'" in narrowed.terms)
        assertEquals("$['orders']", narrowed.within)
    }

    @Test
    fun `previews the start of a long value, without cutting a character in two`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        // Each 😀 takes four bytes, which the preview's limit doesn't divide.
        val text = "x" + "😀".repeat(200)
        JsonStore.create(dir).use { writer -> writer.insert("""{"text": "$text"}""") }

        val hit = backend.search(dir, path("$.text"), after = null, limit = 10).hits.single()
        assertTrue(hit.previewCut)
        assertTrue(hit.preview, hit.preview.startsWith("\"x😀😀"))
        assertTrue(hit.preview, text.startsWith(hit.preview.removePrefix("\"")))
        assertTrue(hit.encodedSize!! >= 800)
    }

    @Test
    fun `pages documents in id order and ends on the last page`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        val ids = JsonStore.create(dir).use { writer -> (1..5).map { writer.insert("""{"n": $it}""").raw } }

        val first = backend.documents(dir, after = null, limit = 2)
        val second = backend.documents(dir, first.next, limit = 2)
        val third = backend.documents(dir, second.next, limit = 2)
        assertEquals(ids, (first.documents + second.documents + third.documents).map { it.docId })
        assertNull("a page that ends with the last document is the last", third.next)
        assertTrue(first.documents.all { it.key == null && it.encodedSize > 0 })
        assertNull(backend.documents(dir, after = null, limit = 5).next)
        assertNull(backend.info(dir).documentKey)
    }

    @Test
    fun `pages documents of a keyed store in key order`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        JsonStore.create(dir, CreationOptions(documentKey = "$.name")).use { writer ->
            for (name in listOf("carol", "alice", "bob")) writer.insert("""{"name": "$name"}""")
        }

        val first = backend.documents(dir, after = null, limit = 2)
        val second = backend.documents(dir, first.next, limit = 2)
        assertEquals(listOf("alice", "bob", "carol"), (first.documents + second.documents).map { it.key })
        assertNull(second.next)
        assertEquals("$.name", backend.info(dir).documentKey)
    }

    @Test
    fun `reads a document as indented JSON, or nothing when it's longer than allowed`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        val id = JsonStore.create(dir).use { writer -> writer.insert("""{"item": {"name": "a"}, "text": "${"x".repeat(500)}"}""").raw }

        val json = backend.readNode(dir, id, nodePre = 0, maxChars = 10_000)!!
        assertTrue(json, json.startsWith("{\n") && "\"name\": \"a\"" in json)
        assertNull(backend.readNode(dir, id, nodePre = 0, maxChars = 100))
    }

    @Test
    fun `reads the node a hit stands for`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        JsonStore.create(dir).use { writer -> writer.insert("""{"order": {"items": [{"sku": "A1", "qty": 0}]}}""") }

        val hit = backend.search(dir, path("$..[?@.qty < 1]"), after = null, limit = 10).hits.single()
        assertEquals("$['order']['items'][0]", hit.path)
        assertEquals("""{"sku": "A1", "qty": 0}""", backend.readNode(dir, hit.docId, hit.nodePre, maxChars = 1000))
    }

    @Test
    fun `reports a document that is no longer in the store`() {
        val dir = temp.newFolder("store").toPath()
        val id = runBlocking {
            JsonStore.create(dir).use { writer -> writer.insert("""{"n": 1}""").also { writer.delete(it) } }
        }
        val e = assertThrows(StoreAccessException::class.java) { runBlocking { backend.readNode(dir, id.raw, 0, 1000) } }
        assertEquals("Document ${id.raw} is no longer in the store.", e.message)
    }

    @Test
    fun `reports a directory without a store`() {
        val dir = temp.newFolder("empty").toPath()
        val e = assertThrows(StoreAccessException::class.java) { runBlocking { backend.info(dir) } }
        assertTrue(e.message, e.message!!.startsWith("There is no Delva store at"))
    }

    @Test
    fun `reports an invalid query or filter with its position`() {
        val error = backend.checkQuery("$.")
        assertTrue(error, error!!.startsWith("Invalid JSONPath at 2: "))
        assertNull(backend.checkQuery("$..book[?@.price < 10]"))
        val query = assertThrows(StoreAccessException::class.java) {
            runBlocking { backend.search(temp.root.toPath(), path("$["), after = null, limit = 1) }
        }
        assertTrue(query.message, query.message!!.startsWith("Invalid JSONPath at "))

        val filterError = backend.checkFilter("@.kind ==")
        assertTrue(filterError, filterError!!.startsWith("Invalid filter at "))
        assertNull(backend.checkFilter("@.kind == 'order' && @.version >= 2"))
        val filter = assertThrows(StoreAccessException::class.java) {
            runBlocking { backend.explain(temp.root.toPath(), path("$", where = "@.kind ==")) }
        }
        assertTrue(filter.message, filter.message!!.startsWith("Invalid filter at "))
    }

    /** A backend over [opened], which gets each store it opens, after [opening] ran with the number of stores before it. */
    private fun recording(opened: MutableList<SecondaryJsonStore>, opening: (Int) -> Unit = {}) = EmbeddedStoreBackend { dir ->
        val number = opened.size
        JsonStore.openSecondary(dir).also {
            opened += it
            opening(number)
        }
    }

    private fun assertClosed(store: SecondaryJsonStore) {
        assertThrows(StoreClosedException::class.java) { runBlocking { store.refresh() } }
    }

    @Test
    fun `closes a store when it's released, and opens it again on the next read`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        JsonStore.create(dir).use { writer -> writer.insert("""{"n": 1}""") }
        val opened = mutableListOf<SecondaryJsonStore>()
        val recording = recording(opened)
        recording.use {
            repeat(2) { assertEquals(1, recording.info(dir).documents) }
            assertEquals("kept open between reads", 1, opened.size)

            recording.release(dir)
            assertClosed(opened.single())
            recording.release(dir)
            recording.release(temp.root.toPath())
            assertEquals(1, recording.info(dir).documents)
            assertEquals(2, opened.size)
        }
        assertClosed(opened.last())
    }

    @Test
    fun `reads the store created in the place of another, with other options`() = runBlocking {
        val dir = temp.newFolder("parent").toPath().resolve("store")
        JsonStore.create(dir).use { writer -> writer.insert("""{"n": 1}""") }
        val opened = mutableListOf<SecondaryJsonStore>()
        recording(opened).use { recording ->
            assertNull(recording.info(dir).documentKey)
            // Windows may keep the names of files that are still open, and then no store can be created there.
            assumeTrue("the store's directory can't be deleted while it's read", dir.toFile().deleteRecursively())

            val gone = assertThrows(StoreAccessException::class.java) { runBlocking { recording.info(dir) } }
            assertTrue(gone.message, gone.message!!.startsWith("There is no Delva store at"))
            assertClosed(opened.single())

            JsonStore.create(dir).close()
            assertNull(recording.info(dir).documentKey)
            assumeTrue("the store's directory can't be deleted while it's read", dir.toFile().deleteRecursively())
            JsonStore.create(dir, CreationOptions(documentKey = "$.id")).use { writer -> writer.insert("""{"id": "a"}""") }
            repeat(2) { assertEquals("$.id", recording.info(dir).documentKey) }
            assertEquals(3, opened.size)
            assertClosed(opened[1])
        }
    }

    @Test
    fun `a store opened by two reads at once is kept once, and the other is closed`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        JsonStore.create(dir).use { writer -> writer.insert("""{"n": 1}""") }
        val opened = mutableListOf<SecondaryJsonStore>()
        lateinit var racing: EmbeddedStoreBackend
        // While the first read's store opens, another read opens its own.
        racing = recording(opened) { if (it == 0) runBlocking { racing.info(dir) } }
        racing.use {
            assertEquals(1, racing.info(dir).documents)
            assertEquals(2, opened.size)
            assertClosed(opened[0])
            assertEquals(1, racing.info(dir).documents)
            assertEquals("the second is kept", 2, opened.size)
        }
        assertClosed(opened[1])
    }

    @Test
    fun `a store that opens while the backend closes is closed too`() {
        val dir = temp.newFolder("store").toPath()
        JsonStore.create(dir).close()
        val opened = mutableListOf<SecondaryJsonStore>()
        lateinit var closing: EmbeddedStoreBackend
        closing = recording(opened) { closing.close() }
        assertThrows(IllegalStateException::class.java) { runBlocking { closing.info(dir) } }
        assertClosed(opened.single())
    }

    @Test
    fun `reports a hit that is past the end of the document its id now names`() {
        val dir = temp.newFolder("store").toPath()
        val hit = runBlocking {
            JsonStore.create(dir).use { writer -> writer.insert("""{"a": [1, 2, {"deep": true}]}""") }
            backend.search(dir, path("$.a[2]"), after = null, limit = 1).hits.single()
        }
        JsonStore.reset(dir)
        runBlocking { JsonStore.open(dir).use { writer -> assertEquals(hit.docId, writer.insert("7").raw) } }
        val e = assertThrows(StoreAccessException::class.java) { runBlocking { backend.readNode(dir, hit.docId, hit.nodePre, 1000) } }
        assertEquals("Document ${hit.docId} no longer has what was listed. Refresh the store to list what it holds now.", e.message)
    }

    @Test
    fun `keeps no store released while it was opening`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        JsonStore.create(dir).use { writer -> writer.insert("""{"n": 1}""") }
        var opens = 0
        lateinit var removing: EmbeddedStoreBackend
        // As when a person removes the store from the list while its log is replayed.
        removing = EmbeddedStoreBackend { opening ->
            opens++
            JsonStore.openSecondary(opening).also { if (opens == 1) removing.release(opening) }
        }
        removing.use {
            assertEquals("the read that opened it still reads it", 1, removing.info(dir).documents)
            assertEquals(1, removing.info(dir).documents)
            assertEquals("the second read opens it again", 2, opens)
            assertEquals("and keeps it", 1, removing.info(dir).documents)
            assertEquals(2, opens)
        }
    }

    @Test
    fun `refuses reads after close`() {
        val dir = temp.newFolder("store").toPath()
        JsonStore.create(dir).close()
        backend.close()
        assertThrows(IllegalStateException::class.java) { runBlocking { backend.info(dir) } }
    }

    @Test
    fun `lists types and pages their objects, each with its document's key and its path`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        JsonStore.create(dir, CreationOptions(documentKey = "$.id")).use { writer ->
            // Keys whose JSON has escapes, as the backend reads each key as JSON.
            for (id in listOf(""""b\"2"""", """"a\\1"""", """"cé3"""")) {
                writer.insert("""{"id": $id, "order": {"lines": 2}}""", mapOf("$.order" to "Order"))
            }
            writer.insert("""{"id": "d4", "customer": {}}""", mapOf("$.customer" to "Customer"))
        }

        assertEquals(listOf(TypeSummary("Customer", 1), TypeSummary("Order", 3)), backend.types(dir))
        val first = backend.objectsOfType(dir, "Order", after = null, limit = 2)
        val second = backend.objectsOfType(dir, "Order", first.next, limit = 2)
        assertNull("a page that ends with the last object is the last", second.next)
        val orders = first.hits + second.hits
        assertEquals("in document order", listOf("b\"2", "a\\1", "cé3"), orders.map { it.documentKey })
        assertTrue(orders.all { it.path == "$['order']" && it.preview == """{"lines":2}""" && it.encodedSize == null })
        assertEquals(listOf("{}"), backend.objectsOfType(dir, "Customer", null, 10).hits.map { it.preview })
        assertEquals(emptyList<StoreHit>(), backend.objectsOfType(dir, "Nobody", null, 10).hits)
    }

    @Test
    fun `verifies a store, reporting each step's progress`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        JsonStore.create(dir).use { writer -> repeat(20) { writer.insert("""{"n": $it}""") } }

        val steps = mutableListOf<VerifyStep>()
        val result = backend.verify(dir) { step, checked, total ->
            assertTrue("$checked of $total", checked >= 0 && total >= 0)
            if (steps.lastOrNull() != step) steps += step
        }
        assertEquals(VerifyStep.entries, steps)
        assertEquals(emptyList<VerifyProblem>(), result.problems)
        assertTrue(result.filesChecked > 0 && result.bytesChecked > 0)
    }

    @Test
    fun `reports damage verify finds`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        val random = Random(7)
        JsonStore.create(dir).use { writer ->
            // Text that doesn't compress, so the documents' fragments fill most of what the data file holds.
            repeat(20) { writer.insert("""{"n": $it, "pad": "${(1..400).map { 'a' + random.nextInt(26) }.joinToString("")}"}""") }
        }
        // The data file is allocated ahead and its unwritten end is zeros; a byte halfway through what was written is
        // inside a document's fragment.
        RandomAccessFile(dir.resolve("data").listDirectoryEntries("*.frag").single().toFile(), "rw").use { file ->
            val start = ByteArray(1 shl 20).also { file.readFully(it) }
            val position = start.indexOfLast { it != 0.toByte() } / 2L
            file.seek(position)
            file.write(start[position.toInt()].toInt() xor 0xFF)
        }

        val result = backend.verify(dir) { _, _, _ -> }
        assertTrue("${result.problems}", result.problems.isNotEmpty())
        assertTrue(result.problems.all { it.location.isNotEmpty() && it.detail.isNotEmpty() })
        assertTrue("the damaged document is named", result.damagedDocuments.isNotEmpty())
    }

    @Test
    fun `names the format of a store another version of Delva wrote, and leaves it exactly as it was`() {
        val newer = storeInFormat("newer", 3)
        val before = contents(newer)

        val e = assertThrows(StoreAccessException::class.java) { runBlocking { backend.info(newer) } }
        assertEquals("This store is in format 3, which a newer version of Delva writes; this plugin reads formats 1, 2.", e.message)
        assertEquals(before, contents(newer))

        val older = assertThrows(StoreAccessException::class.java) { runBlocking { backend.info(storeInFormat("older", 0)) } }
        assertEquals("This store is in format 0, which an older version of Delva writes; this plugin reads formats 1, 2.", older.message)
    }

    @Test
    @OptIn(ExperimentalDelvaApi::class)
    fun `gives a store's vector field, and reads the format a store with one is in`() = runBlocking {
        val plain = temp.newFolder("plain").toPath()
        JsonStore.create(plain).close()
        assertNull(backend.info(plain).vectorField)

        for (metric in VectorMetric.entries) {
            val dir = temp.newFolder("vectors-$metric").toPath()
            val field = VectorField("$.embedding", 3, metric, required = metric == VectorMetric.EUCLIDEAN)
            JsonStore.create(dir, CreationOptions().withVectorField(field)).use { writer ->
                writer.insert("""{"embedding": [0.5, -1, 2]}""")
                writer.insert("""{"embedding": [1, 0, 0]}""")
            }

            assertEquals(StoreProbe.Readable(2), backend.probe(dir))
            val info = backend.info(dir)
            assertEquals(2, info.documents)
            val summary = VectorFieldSummary("$.embedding", 3, VectorFieldSummary.Metric.valueOf(metric.name), field.required)
            assertEquals(summary, info.vectorField)
            assertEquals(emptyList<VerifyProblem>(), backend.verify(dir) { _, _, _ -> }.problems)
        }
    }

    @Test
    fun `names the remedy for a search the store refuses in the plugin's own words`() {
        val dir = temp.newFolder("store").toPath()
        runBlocking {
            JsonStore.create(dir, CreationOptions(excludedKeys = setOf("note"))).use { writer -> writer.insert("""{"note": "x"}""") }
        }

        val notIndexed = assertThrows(StoreAccessException::class.java) {
            runBlocking { backend.search(dir, StoreQuery.ByKeyValue("note", "x", valueIsText = true, wholeDocuments = false), null, 10) }
        }
        assertEquals(
            "The store cannot answer this search: the key \"note\" isn't indexed by this store. What a store indexes is fixed when it is created.",
            notIndexed.message,
        )

        val deep = "$" + ".a".repeat(32)
        val tooManySegments = assertThrows(StoreAccessException::class.java) { runBlocking { backend.search(dir, path(deep), null, 10) } }
        assertEquals("The store refuses this search: $deep has 32 segments; a search takes at most 31.", tooManySegments.message)
    }

    @Test
    @OptIn(ExperimentalDelvaApi::class)
    fun `finds the documents nearest to a vector, within a distance and among those a filter accepts`() {
        val dir = temp.newFolder("store").toPath()
        val options = CreationOptions(documentKey = "$.name").withVectorField(VectorField("$.v", 2, VectorMetric.EUCLIDEAN))
        runBlocking {
            JsonStore.create(dir, options).use { writer ->
                writer.insert("""{"name": "a", "kind": "x", "v": [0, 0]}""")
                writer.insert("""{"name": "b", "kind": "y", "v": [3, 4]}""")
                writer.insert("""{"name": "c", "kind": "x", "v": [1, 0]}""")
                writer.insert("""{"name": "d", "kind": "x"}""")
            }
        }
        fun nearest(k: Int = 10, maxDistance: Float? = null, where: String? = null, scan: Boolean = false) =
            runBlocking { backend.search(dir, StoreQuery.ByVector(listOf(0f, 0f), k, maxDistance, where, scan), null, limit = 1) }

        val all = nearest()
        assertEquals("all on one page, whatever the limit", listOf("a", "c", "b"), all.hits.map { it.documentKey })
        assertNull(all.next)
        assertEquals(listOf(0f, 1f, 5f), all.hits.map { it.distance })
        val first = all.hits.first()
        assertEquals(0L, first.nodePre)
        assertEquals("$", first.path)
        assertEquals("""{"name":"a","kind":"x","v":[0,0]}""", first.preview)
        assertNotNull(first.encodedSize)

        assertEquals(listOf("a", "c"), nearest(k = 2).hits.map { it.documentKey })
        assertEquals(listOf("a", "c"), nearest(maxDistance = 2f).hits.map { it.documentKey })
        assertEquals(listOf("b"), nearest(where = "@.kind == 'y'").hits.map { it.documentKey })
        assertEquals(listOf("a", "c"), nearest(where = "@.kind != 'y'", scan = true).hits.map { it.documentKey })
        val needsScan = assertThrows(StoreAccessException::class.java) { nearest(where = "@.kind != 'y'") }
        assertTrue(needsScan.message, needsScan.message!!.startsWith("No index term narrows Where, so the search would test every"))
        val badFilter = assertThrows(StoreAccessException::class.java) { nearest(where = "@.kind ==") }
        assertTrue(badFilter.message, badFilter.message!!.startsWith("Invalid filter at "))

        val longer = assertThrows(StoreAccessException::class.java) {
            runBlocking { backend.search(dir, StoreQuery.ByVector(listOf(1f, 2f, 3f), 10, null, null, false), null, 10) }
        }
        assertEquals("The store's vectors have 2 numbers, and this one has 3.", longer.message)
    }

    @Test
    @OptIn(ExperimentalDelvaApi::class)
    fun `reads the vector a document holds`() = runBlocking {
        val dir = temp.newFolder("store").toPath()
        val (with, without) = JsonStore.create(dir, CreationOptions().withVectorField(VectorField("$.v", 2, VectorMetric.DOT_PRODUCT))).use { writer ->
            writer.insert("""{"v": [0.25, -1.5e2]}""").raw to writer.insert("""{"n": 1}""").raw
        }

        assertEquals(listOf(0.25f, -150f), parseVector(backend.vectorOf(dir, with)!!))
        assertNull(backend.vectorOf(dir, without))
    }

    @Test
    @OptIn(ExperimentalDelvaApi::class)
    fun `explains a vector search the store can't run`() {
        val plain = temp.newFolder("plain").toPath()
        val plainId = runBlocking { JsonStore.create(plain).use { writer -> writer.insert("""{"v": [1, 0]}""").raw } }
        val noField = "The store has no vector field: it was created without one, so it cannot be searched by vector."
        val search = assertThrows(StoreAccessException::class.java) {
            runBlocking { backend.search(plain, StoreQuery.ByVector(listOf(1f, 0f), 10, null, null, false), null, 10) }
        }
        assertEquals(noField, search.message)
        assertEquals(noField, assertThrows(StoreAccessException::class.java) { runBlocking { backend.vectorOf(plain, plainId) } }.message)

        val cosine = temp.newFolder("cosine").toPath()
        runBlocking { JsonStore.create(cosine, CreationOptions().withVectorField(VectorField("$.v", 2, VectorMetric.COSINE))).close() }
        val zero = assertThrows(StoreAccessException::class.java) {
            runBlocking { backend.search(cosine, StoreQuery.ByVector(listOf(0f, -0f), 10, null, null, false), null, 10) }
        }
        assertEquals("The store measures distances by cosine, and a vector of zeros has no direction to measure them by.", zero.message)
    }

    @Test
    fun `probes whether a directory holds a store it reads`() = runBlocking {
        assertEquals(StoreProbe.NoStore, backend.probe(temp.newFolder("empty").toPath()))

        val current = temp.newFolder("current").toPath()
        JsonStore.create(current).use { writer -> writer.insert("""{"n": 1}""") }
        assertEquals(StoreProbe.Readable(1), backend.probe(current))

        val newer = storeInFormat("newer", 3)
        val before = contents(newer)
        val other = backend.probe(newer)
        assertEquals(StoreProbe.OtherFormat(3, listOf(1, 2)), other)
        assertTrue((other as StoreProbe.OtherFormat).message, other.message.startsWith("This store is in format 3, which a newer"))
        assertEquals(before, contents(newer))

        val damaged = temp.newFolder("damaged").toPath()
        JsonStore.create(damaged).use { writer -> writer.insert("""{"n": 1}""") }
        for (manifest in damaged.listDirectoryEntries("MANIFEST-*")) {
            val bytes = manifest.readBytes()
            bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0xFF).toByte()
            manifest.writeBytes(bytes)
        }
        val probe = backend.probe(damaged)
        assertTrue("$probe", probe is StoreProbe.Damaged && probe.message.startsWith("The store is damaged: "))
    }

    /**
     * A closed store with a document, whose MANIFESTs are then rewritten as another version of Delva could have written
     * them: format [version] in the u16 after the magic, little-endian, and a CRC32C of everything before the last four
     * bytes in those bytes, so the MANIFEST reads as another format rather than as damage.
     */
    private fun storeInFormat(name: String, version: Int): Path {
        val dir = temp.newFolder(name).toPath()
        runBlocking { JsonStore.create(dir).use { writer -> writer.insert("""{"n": 1}""") } }
        for (manifest in dir.listDirectoryEntries("MANIFEST-*")) {
            val bytes = ByteBuffer.wrap(manifest.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            bytes.putShort(4, version.toShort())
            val crc = CRC32C().apply { update(bytes.array(), 0, bytes.capacity() - 4) }
            bytes.putInt(bytes.capacity() - 4, crc.value.toInt())
            manifest.writeBytes(bytes.array())
        }
        return dir
    }

    /** A SHA-256 of every file under [dir], by its path in [dir], to tell that nothing changed. */
    private fun contents(dir: Path): Map<String, String> = Files.walk(dir).use { files ->
        files.filter(Files::isRegularFile).toList().associate { file ->
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input -> DigestInputStream(input, digest).transferTo(OutputStream.nullOutputStream()) }
            dir.relativize(file).toString() to HexFormat.of().formatHex(digest.digest())
        }
    }

    private fun path(query: String, where: String? = null, wholeDocuments: Boolean = false, scan: Boolean = true) =
        StoreQuery.ByPath(query, where, wholeDocuments, scan)
}
