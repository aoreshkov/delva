package app.oreshkov.delva.intellij.store

import com.intellij.openapi.components.service
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Path

class DelvaStoreListTest : BasePlatformTestCase() {
    // The paths needn't exist: the list only names directories. This one is outside the project.
    private val root = FileUtil.createTempDirectory("delva-list", null, true).toPath()
    private lateinit var list: DelvaStoreList
    private lateinit var local: DelvaLocalStoreList

    override fun setUp() {
        super.setUp()
        clearStoreLists(project)
        list = DelvaStoreList.getInstance(project)
        local = project.service()
    }

    fun `test lists a directory once, in its normal form, and tells listeners`() {
        var changes = 0
        project.messageBus.connect(testRootDisposable).subscribe(DelvaStoreList.TOPIC, DelvaStoreList.Listener { changes++ })
        val dir = root.resolve("stores").resolve("orders")

        val listed = list.add(root.resolve("stores").resolve("other").resolve("..").resolve("orders"))
        assertEquals(dir.toAbsolutePath().normalize(), listed)
        assertEquals(listed, list.add(dir))
        assertEquals(listOf(listed), list.stores)
        assertEquals("the second add changed nothing", 1, changes)

        assertTrue(list.remove(dir))
        assertFalse(list.remove(dir))
        assertEquals(emptyList<Path>(), list.stores)
        assertEquals(2, changes)
    }

    fun `test tells listeners of a list loaded again, but not of the one loaded while it's created`() {
        var changes = 0
        project.messageBus.connect(testRootDisposable).subscribe(DelvaStoreList.TOPIC, DelvaStoreList.Listener { changes++ })
        val saved = DelvaStoreList.Paths().apply { dirs.add(key(root.resolve("orders"))) }
        // As the platform creates it: a listener that read the list then would ask for it before it exists.
        val created = DelvaLocalStoreList(project)
        created.loadState(saved)
        assertEquals(0, changes)

        created.initializeComponent()
        created.loadState(saved)
        assertEquals(1, changes)
    }

    fun `test keeps a directory inside the project in the shared list, and one outside it in the workspace's`() {
        val inside = list.add(Path.of(project.basePath!!).resolve("data").resolve("orders"))
        val outside = list.add(root.resolve("orders"))

        assertEquals(listOf(key(inside)), list.state.dirs)
        assertEquals(listOf(key(outside)), local.state.dirs)
        assertEquals(listOf(inside, outside), list.stores)

        assertTrue(list.remove(outside))
        assertEquals(emptyList<String>(), local.state.dirs)
        assertEquals(listOf(inside), list.stores)
    }

    fun `test doesn't list a directory outside the project that the shared list names`() {
        val outside = root.resolve("shared")
        val base = Path.of(project.basePath!!)
        val inside = base.resolve("data")
        list.loadState(DelvaStoreList.Paths().apply {
            dirs.add(key(outside))
            dirs.add(key(base.resolve("data").resolve("..").resolve("..").resolve("escaped")))
            dirs.add("//host/share/store")
            dirs.add(key(inside))
        })
        assertEquals(listOf(inside), list.stores)

        assertEquals("a person can still add it, to the workspace file", outside, list.add(outside))
        assertEquals(listOf(key(outside)), local.state.dirs)
        assertEquals(listOf(inside, outside), list.stores)

        assertTrue(list.remove(outside))
        assertEquals(listOf(inside), list.stores)
    }

    fun `test saves the list in order, as system-independent paths`() {
        val before = local.state.modificationCount
        val a = list.add(root.resolve("a"))
        val b = list.add(root.resolve("b"))
        assertTrue("a change is saved", local.state.modificationCount > before)
        assertTrue(local.state.dirs.none { '\\' in it })

        val saved = DelvaStoreList.Paths().apply { copyFrom(local.state) }
        clearStoreLists(project)
        local.loadState(saved)
        assertEquals(listOf(a, b), list.stores)
    }

    private fun key(dir: Path): String = FileUtil.toSystemIndependentName(dir.toString())
}
