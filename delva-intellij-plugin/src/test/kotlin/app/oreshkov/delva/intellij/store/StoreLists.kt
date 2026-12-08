package app.oreshkov.delva.intellij.store

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project

/** Empties the project's list of stores, both where it keeps those inside the project and where it keeps the others. */
internal fun clearStoreLists(project: Project) {
    project.service<DelvaLocalStoreList>().loadState(DelvaStoreList.Paths())
    DelvaStoreList.getInstance(project).loadState(DelvaStoreList.Paths())
}
