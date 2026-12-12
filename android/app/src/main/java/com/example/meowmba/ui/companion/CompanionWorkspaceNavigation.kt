package com.example.meowmba.ui.companion

import com.example.meowmba.core.database.ProjectDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Navigation is scoped to the owner; active project work still gates deletion. */
internal class CompanionWorkspaceNavigation(
    private val scope: CoroutineScope,
    private val projectDao: ProjectDao?,
    private val state: MutableStateFlow<CompanionState>,
    private val cancelPlanning: () -> Unit,
    private val selectProject: (Long, String, Long) -> Unit,
    private val leaveProject: () -> Unit,
    private val onDeleted: (Long) -> Unit = {},
) {
    fun openProject(id: Long) {
        // Invalidate the previous request at the user's navigation intent,
        // before Room lookup can suspend and a pending creation finish.
        cancelPlanning()
        scope.launch {
            val dao = projectDao ?: return@launch
            val project = dao.getById(id) ?: return@launch
            dao.touch(id, System.currentTimeMillis())
            selectProject(project.id, project.name, project.conversationId)
            state.value = state.value.copy(
                showProjectsScreen = true,
                showTiles = false,
                isChatExpanded = false,
            )
        }
    }

    fun deleteProject(id: Long) {
        if (state.value.activeTasks.any { it.projectId == id && !it.isTerminal }) {
            state.value = state.value.copy(projectWorkMessage = "Stop the project's active actions before removing it.")
            return
        }
        scope.launch {
            val dao = projectDao ?: return@launch
            dao.deleteById(id)
            onDeleted(id)
            if (state.value.activeProjectId == id) leaveProject()
        }
    }

}
