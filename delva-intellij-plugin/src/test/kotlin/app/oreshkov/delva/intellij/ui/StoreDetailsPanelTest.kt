package app.oreshkov.delva.intellij.ui

import app.oreshkov.delva.JsonStore
import app.oreshkov.delva.intellij.actions.StoredNode
import app.oreshkov.delva.intellij.actions.openNode
import app.oreshkov.delva.intellij.store.VectorFieldSummary
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import javax.swing.JEditorPane

class StoreDetailsPanelTest : BasePlatformTestCase() {
    // The light project outlives the test and keeps the store open, so the directory goes when the JVM does.
    private val dir: Path = FileUtil.createTempDirectory("delva-details", null, true).toPath().resolve("orders")

    override fun tearDown() {
        try {
            val editors = FileEditorManager.getInstance(project)
            editors.openFiles.forEach(editors::closeFile)
        } finally {
            super.tearDown()
        }
    }

    fun `test lists a store's documents a page at a time`() {
        runBlocking { JsonStore.create(dir).use { writer -> repeat(150) { writer.insert("""{"n": $it}""") } } }
        val panel = StoreDetailsPanel(project)

        panel.show(dir)
        assertTrue(panel.isReading)
        waitUntil("the first page") { !panel.isReading }
        assertEquals(100, panel.listed.size)
        assertTrue(panel.hasMore)

        panel.loadMore()
        waitUntil("the second page") { !panel.isReading }
        assertEquals(150, panel.listed.size)
        assertFalse(panel.hasMore)
        assertEquals("each document once, in id order", panel.listed.map { it.docId }.sorted(), panel.listed.map { it.docId })

        panel.show(null)
        assertEmpty(panel.listed)
    }

    fun `test opens a document read-only, and the same editor again`() {
        // Too long for one line of 80 columns, but its inner object fits one.
        val sku = "x".repeat(55)
        runBlocking { JsonStore.create(dir).use { writer -> writer.insert("""{"order": {"sku": "$sku"}, "n": 1}""") } }
        val panel = StoreDetailsPanel(project)
        panel.show(dir)
        waitUntil("the documents") { panel.listed.size == 1 }
        val document = panel.listed.single()
        val editors = FileEditorManager.getInstance(project)

        // Twice before the first read is over, as an impatient person does.
        val reads = List(2) { openNode(project, dir, StoredNode(document))!! }
        waitUntil("the editor") { reads.all { it.isCompleted } }
        val file = editors.openFiles.single() as LightVirtualFile
        assertEquals("orders #${document.docId}.json", file.name)
        assertFalse(file.isWritable)
        assertEquals("{\n  \"order\": {\"sku\": \"$sku\"},\n  \"n\": 1\n}", file.content.toString())

        assertNull("nothing is read for a document an editor shows", openNode(project, dir, StoredNode(document)))
        assertSame(file, editors.openFiles.single())
    }

    fun `test shows a directory as it's named, though the name reads as HTML`() {
        // `<` can't be in a name on Windows, but an entity can.
        val odd = dir.resolveSibling("a&lt;b")
        runBlocking { JsonStore.create(odd).close() }
        val panel = StoreDetailsPanel(project)

        panel.show(odd)
        waitUntil("the summary") { panel.summary != null }
        val shown = UIUtil.uiTraverser(panel).filter(JEditorPane::class.java).map { it.document.getText(0, it.document.length) }
        assertTrue(shown.joinToString("\n"), shown.any { odd.toString() in it })
    }

    fun `test describes a vector field`() {
        val cosine = VectorFieldSummary("$.embedding", 768, VectorFieldSummary.Metric.COSINE, required = false)
        assertEquals("$.embedding, 768 dimensions, cosine", describeVectorField(cosine))
        val one = VectorFieldSummary("$['v']", 1, VectorFieldSummary.Metric.DOT_PRODUCT, required = true)
        assertEquals("$['v'], 1 dimension, dot product; every document has one", describeVectorField(one))
        val euclidean = VectorFieldSummary("$.e", 3, VectorFieldSummary.Metric.EUCLIDEAN, required = false)
        assertEquals("$.e, 3 dimensions, Euclidean", describeVectorField(euclidean))
    }

    private fun waitUntil(what: String, condition: () -> Boolean) =
        PlatformTestUtil.waitWithEventsDispatching("no $what in time", condition, 30)
}
