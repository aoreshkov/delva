package app.oreshkov.delva.intellij.store

import com.intellij.openapi.components.State
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.streams.asSequence

/** The list as the platform saves it, in a project on disk. */
class DelvaStoreListStorageTest : HeavyPlatformTestCase() {
    fun `test shares a directory inside the project, relative to it, and not one outside it`() {
        val base = Path.of(project.basePath!!)
        val list = DelvaStoreList.getInstance(project)
        list.add(base.resolve("data").resolve("orders"))
        // Beside the project rather than in the temporary directory, which a heavy test's project is.
        list.add(base.resolveSibling("${base.fileName}-elsewhere").resolve("archive"))

        PlatformTestUtil.saveProject(project, true)

        val saved = Files.walk(base).use { files ->
            files.asSequence().filter { it.isRegularFile() }.map { it.readText() }.single { "\"DelvaStores\"" in it }
        }
        assertTrue(saved, "\$PROJECT_DIR\$/data/orders" in saved)
        assertFalse(saved, "archive" in saved)
    }

    // A test project doesn't save the workspace file's components, so this pins where they go instead.
    fun `test keeps a directory outside the project in the workspace file`() {
        val state = DelvaLocalStoreList::class.java.getAnnotation(State::class.java)
        assertEquals(StoragePathMacros.WORKSPACE_FILE, state.storages.single().value)
    }
}
