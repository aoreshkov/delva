package app.oreshkov.delva.serialization

import app.oreshkov.delva.DelvaImplementationApi
import app.oreshkov.delva.DiffValue
import app.oreshkov.delva.Difference
import app.oreshkov.delva.DifferenceKind
import app.oreshkov.delva.DocId
import app.oreshkov.delva.ExperimentalDelvaApi
import app.oreshkov.delva.NodeRef
import app.oreshkov.delva.QueryPlan
import app.oreshkov.delva.SearchPage
import app.oreshkov.delva.StoreInfo
import app.oreshkov.delva.TypeInfo
import app.oreshkov.delva.TypePage
import app.oreshkov.delva.VectorQueryPlan
import app.oreshkov.delva.VerifyIssue
import app.oreshkov.delva.VerifyIssueKind
import app.oreshkov.delva.VerifyReport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * A fake of a store, written outside Delva's own module as an application's tests are, can make everything a store's
 * functions return. That this compiles is most of the test.
 */
@OptIn(DelvaImplementationApi::class, ExperimentalDelvaApi::class)
class FakeResultsTest {
    private val node = NodeRef(DocId(7), 0)

    @Test
    fun `a fake can return every result`() {
        assertNull(SearchPage(emptyList(), cursor = null).cursor)
        assertEquals(listOf(node), TypePage(listOf(node), cursor = null).nodes)
        assertEquals(2, TypeInfo("Order", 2).approximateCount)
        assertEquals(3, StoreInfo(approximateDocumentCount = 3, deletedDocumentCount = 1, secondary = false).approximateDocumentCount)
        assertEquals("'a' == 1", QueryPlan(fullScan = false, terms = "'a' == 1").terms)
        assertEquals(5, VectorQueryPlan(vectors = 5, fullScan = true, terms = null, readsDocuments = false).vectors)
        val left = DiffValue(node, "1", truncated = false, type = null)
        assertEquals(left, Difference("$['a']", DifferenceKind.REMOVED, left, right = null).left)
        val issue = VerifyIssue(VerifyIssueKind.LOG_RECORD, "control-000001.log at 64", "checksum", damagedBytes = 8, document = DocId(7))
        assertFalse(VerifyReport(1, 64, 1, 1, 0, listOf(issue)).intact)
    }
}
