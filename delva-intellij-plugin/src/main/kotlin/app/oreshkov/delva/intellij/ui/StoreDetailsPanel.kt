package app.oreshkov.delva.intellij.ui

import app.oreshkov.delva.intellij.DelvaBundle
import app.oreshkov.delva.intellij.actions.StoredNode
import app.oreshkov.delva.intellij.actions.excludeFromIndexing
import app.oreshkov.delva.intellij.actions.isIndexed
import app.oreshkov.delva.intellij.actions.notify
import app.oreshkov.delva.intellij.store.DelvaStoresService
import app.oreshkov.delva.intellij.store.DocumentEntry
import app.oreshkov.delva.intellij.store.DocumentPage
import app.oreshkov.delva.intellij.store.StoreAccessException
import app.oreshkov.delva.intellij.store.StoreSummary
import app.oreshkov.delva.intellij.store.VectorFieldSummary
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.CollectionListModel
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.InlineBanner
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBList
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.AlignY
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.components.BorderLayoutPanel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.text.NumberFormat
import javax.swing.JComponent
import javax.swing.JList

/**
 * What the selected store holds: its summary, then its documents a page at a time, each opened in an editor on a
 * double click or Enter. Touched on the EDT only; reads run on the project's coroutine scope.
 */
internal class StoreDetailsPanel(private val project: Project) : BorderLayoutPanel(), UiDataProvider {
    // Fetched where it's used, as the platform asks of services, rather than kept.
    private val stores: DelvaStoresService get() = DelvaStoresService.getInstance(project)
    private val documents = CollectionListModel<DocumentEntry>()
    private val list = JBList(documents)
    private val documentsPane = ScrollPaneFactory.createScrollPane(list, true)
    private val more = ActionLink(DelvaBundle.message("explorer.documents.more")) { loadMore() }.apply {
        border = JBUI.Borders.empty(4, 8)
    }
    private var shown: Path? = null
    private var next: String? = null
    private var loading: Job? = null

    init {
        configureNodeList(list, DocumentRenderer())
        list.emptyText.text = DelvaBundle.message("explorer.documents.empty")
        list.accessibleContext.accessibleName = DelvaBundle.message("explorer.tab.documents")
    }

    /** The summary of the store shown, once it's read, else null; read from any thread, as actions' updates do. */
    @Volatile
    var summary: StoreSummary? = null
        private set

    /** Shows what the store in [dir] holds now, or nothing for null. */
    fun show(dir: Path?) {
        cancel()
        shown = dir
        summary = null
        documents.removeAll()
        next = null
        if (dir == null) {
            display(null, null)
            return
        }
        display(panel { row { label(DelvaBundle.message("explorer.loading")) } }, null)
        loading = stores.launch {
            val content = try {
                val summary = stores.backend.info(dir)
                val page = stores.backend.documents(dir, null, PAGE_SIZE)
                Loaded(summary, page, isIndexed(project, dir))
            } catch (e: StoreAccessException) {
                Failed(e.message.orEmpty())
            }
            withContext(Dispatchers.EDT) {
                if (shown != dir) return@withContext
                loading = null
                when (content) {
                    is Loaded -> {
                        summary = content.summary
                        documents.replaceAll(content.page.documents)
                        next = content.page.next
                        // The list's title, above it, is for the eye only.
                        list.accessibleContext.accessibleName = documentsTitle(content.summary)
                        display(header(dir, content), documentsPane)
                    }
                    is Failed -> displayFailure(content.reason)
                }
            }
        }
    }

    /** The documents listed so far. */
    val listed: List<DocumentEntry> get() = documents.items

    /** Whether the store holds documents past those listed. */
    val hasMore: Boolean get() = next != null

    /** Whether a read is under way; a cancelled one no longer is. */
    val isReading: Boolean get() = loading != null

    /** Lists the next page of documents, unless a read is under way. */
    fun loadMore() {
        val dir = shown ?: return
        val after = next ?: return
        if (isReading) return
        more.isEnabled = false
        loading = stores.launch {
            val page = try {
                stores.backend.documents(dir, after, PAGE_SIZE)
            } catch (e: StoreAccessException) {
                withContext(Dispatchers.EDT) {
                    if (shown != dir) return@withContext
                    loading = null
                    displayFailure(e.message.orEmpty())
                }
                return@launch
            }
            withContext(Dispatchers.EDT) {
                if (shown != dir || next != after) return@withContext
                loading = null
                documents.add(page.documents)
                next = page.next
                more.isEnabled = true
                more.isVisible = next != null
            }
        }
    }

    /** Stops a read in progress. */
    fun cancel() {
        loading?.cancel()
        loading = null
    }

    override fun uiDataSnapshot(sink: DataSink) {
        sink.selectedNodes(project, shown ?: return, list.selectedValuesList.map { StoredNode(it) })
    }

    private fun exclude(dir: Path, banner: InlineBanner) {
        stores.launch {
            val excluded = excludeFromIndexing(project, dir)
            withContext(Dispatchers.EDT) {
                if (excluded) banner.close()
                else notify(project, DelvaBundle.message("explorer.indexed.notExcluded", dir), NotificationType.WARNING)
            }
        }
    }

    /** Shows [reason] in place of the store, and has a screen reader say it, as the focus may be in what it replaces. */
    private fun displayFailure(reason: String) {
        display(failure(reason), null)
        announce(this, reason)
    }

    private fun display(north: JComponent?, center: JComponent?) {
        removeAll()
        if (north != null) addToTop(north)
        if (center != null) {
            addToCenter(center)
            more.isEnabled = true
            more.isVisible = next != null
            addToBottom(more)
        }
        revalidate()
        repaint()
    }

    private fun header(dir: Path, loaded: Loaded): JComponent {
        val summary = loaded.summary
        val numbers = NumberFormat.getIntegerInstance()
        return panel {
            if (loaded.indexed) {
                val banner = InlineBanner(DelvaBundle.message("explorer.indexed"), EditorNotificationPanel.Status.Info)
                banner.addAction(DelvaBundle.message("explorer.indexed.exclude")) { exclude(dir, banner) }
                row { cell(banner).align(AlignX.FILL) }
            }
            // Values as plain text, since the label reads HTML and a directory, a writer's name, a key or a vector
            // field's path can have `<` and `&` in it.
            row(DelvaBundle.message("explorer.details.path")) { text(StringUtil.escapeXmlEntities(dir.toString())) }
            row(DelvaBundle.message("explorer.details.documents")) { text(numbers.format(summary.documents)) }
            row(DelvaBundle.message("explorer.details.deleted")) { text(numbers.format(summary.deletedDocuments)) }
            row(DelvaBundle.message("explorer.details.writer")) {
                text(StringUtil.escapeXmlEntities(summary.writer ?: DelvaBundle.message("explorer.details.writer.none")))
            }
            summary.documentKey?.let { key ->
                row(DelvaBundle.message("explorer.details.documentKey")) { text(StringUtil.escapeXmlEntities(key)) }
            }
            summary.vectorField?.let { field ->
                row(DelvaBundle.message("explorer.details.vectorField")) { text(StringUtil.escapeXmlEntities(describeVectorField(field))) }
            }
            row { label(documentsTitle(summary)).bold() }
        }.apply { border = JBUI.Borders.empty(0, 8) }
    }

    /** What the list of documents is titled: the documents, and the order they're in. */
    private fun documentsTitle(summary: StoreSummary): String =
        DelvaBundle.message(if (summary.documentKey != null) "explorer.documents.byKey" else "explorer.documents.byId")

    private sealed interface Content
    private class Loaded(val summary: StoreSummary, val page: DocumentPage, val indexed: Boolean) : Content
    private class Failed(val reason: String) : Content

    private companion object {
        const val PAGE_SIZE = 100
    }
}

/** [reason] beside an error icon; as plain text, since the label reads HTML and a query has `<` and `&` in it. */
internal fun failure(reason: String): JComponent = panel {
    row {
        icon(AllIcons.General.Error).align(AlignY.TOP)
        text(StringUtil.escapeXmlEntities(reason))
    }
}.apply { border = JBUI.Borders.empty(0, 8) }

/** [field] as a person reads it, such as `$.embedding, 768 dimensions, cosine`. */
internal fun describeVectorField(field: VectorFieldSummary): String {
    val metric = DelvaBundle.message("explorer.details.vectorField.metric.${field.metric.name}")
    val key = if (field.required) "explorer.details.vectorField.required" else "explorer.details.vectorField.value"
    return DelvaBundle.message(key, field.path, field.dimensions, metric)
}

/** A document as its key, or its id in a store without keys, then its id and roughly how large it is. */
private class DocumentRenderer : ColoredListCellRenderer<DocumentEntry>() {
    override fun customizeCellRenderer(
        list: JList<out DocumentEntry>,
        value: DocumentEntry?,
        index: Int,
        selected: Boolean,
        hasFocus: Boolean,
    ) {
        if (value == null) return
        val id = DelvaBundle.message("explorer.documents.id", value.docId.toString())
        if (value.key != null) {
            append(value.key)
            append("  $id", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        } else {
            append(id)
        }
        append("  ${StringUtil.formatFileSize(value.encodedSize)}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
    }
}
