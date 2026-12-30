package app.oreshkov.delva.intellij.store

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.util.messages.Topic
import java.nio.file.Path

/**
 * The store directories a project lists in the Delva tool window. One inside the project is kept in the project's
 * `delva.xml`, where the platform writes it relative to the project, so the list can be shared like run configurations.
 * One outside it, such as under a person's home, is kept in the workspace file, which isn't shared: its path is that
 * person's and means nothing on another machine. A directory outside the project that `delva.xml` names isn't listed:
 * whoever commits the file could otherwise make the IDE read any directory, or connect to another host's share.
 */
@Service(Service.Level.PROJECT)
@State(name = "DelvaStores", storages = [Storage("delva.xml")])
internal class DelvaStoreList(project: Project) : SavedStoreList(project) {

    class Paths : BaseState() {
        /** System-independent absolute paths, in the order they were added. */
        var dirs by list<String>()

        // A list property doesn't count changes made in place, and an unchanged count isn't saved.
        internal fun add(dir: String): Boolean = dirs.add(dir).also { incrementModificationCount() }

        internal fun remove(dir: String): Boolean = dirs.remove(dir).also { if (it) incrementModificationCount() }
    }

    /** The directories `delva.xml` names inside the project, then those the workspace file does, each in the order they were added. */
    val stores: List<Path> get() = (shared + local.state.dirs).distinct().map(::pathOf)

    /** What `delva.xml` names inside the project, the only part of it that's listed. */
    private val shared: List<String> get() = state.dirs.filter { isInProject(pathOf(it)) }

    /**
     * Adds [dir] at the end unless it's listed already, in `delva.xml` when it's inside the project and in the workspace
     * file when it isn't, and returns it as listed.
     */
    fun add(dir: Path): Path {
        val key = keyOf(dir)
        if (key !in shared && key !in local.state.dirs) {
            (if (isInProject(dir)) state else local.state).add(key)
            changed()
        }
        return pathOf(key)
    }

    /** Removes [dir], wherever it's kept, and returns false when it isn't listed. */
    fun remove(dir: Path): Boolean {
        val key = keyOf(dir)
        // Both, in case an older version of the plugin, or a person, has put it in each.
        val removed = state.remove(key) or local.state.remove(key)
        if (removed) changed()
        return removed
    }

    private val local: DelvaLocalStoreList get() = project.service()

    private fun isInProject(dir: Path): Boolean {
        val base = project.basePath ?: return false
        return dir.toAbsolutePath().normalize().startsWith(Path.of(base).toAbsolutePath().normalize())
    }

    private fun keyOf(dir: Path): String = FileUtil.toSystemIndependentName(dir.toAbsolutePath().normalize().toString())

    private fun pathOf(key: String): Path = Path.of(FileUtil.toSystemDependentName(key))

    /** Told whenever stores are added or removed, or loaded again after the list was created, on the thread that did it, which needn't be the EDT. */
    fun interface Listener {
        fun storesChanged()
    }

    companion object {
        @Topic.ProjectLevel
        val TOPIC: Topic<Listener> = Topic(Listener::class.java, Topic.BroadcastDirection.NONE)

        fun getInstance(project: Project): DelvaStoreList = project.service()
    }
}

/** The directories outside the project that [DelvaStoreList] lists, kept in the workspace file. */
@Service(Service.Level.PROJECT)
@State(name = "DelvaLocalStores", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
internal class DelvaLocalStoreList(project: Project) : SavedStoreList(project)

/** Directories saved by the platform, which tells [DelvaStoreList.TOPIC] when they change or are loaded again. */
internal abstract class SavedStoreList(protected val project: Project) :
    SimplePersistentStateComponent<DelvaStoreList.Paths>(DelvaStoreList.Paths()) {

    /**
     * Whether the platform has finished creating the service. It loads the saved state first while doing so, when a
     * listener that read the list would ask for the service again before it exists; whatever asks for it afterwards
     * sees that state anyway.
     */
    private var initialized = false

    override fun initializeComponent() {
        initialized = true
    }

    override fun loadState(state: DelvaStoreList.Paths) {
        super.loadState(state)
        if (initialized) changed()
    }

    protected fun changed() {
        project.messageBus.syncPublisher(DelvaStoreList.TOPIC).storesChanged()
    }
}
