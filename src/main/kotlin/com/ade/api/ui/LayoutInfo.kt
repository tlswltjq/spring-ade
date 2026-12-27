package com.ade.api.ui

import com.ade.api.ViewerSource
import com.ade.application.GetProjects
import com.ade.domain.Project
import com.ade.domain.ProjectId
import com.ade.domain.ProjectState
import com.ade.domain.Viewer
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionException
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

// 모든 화면의 왼쪽 메뉴에 보여 줄 것. templates/ui/layout.html이 읽는다. 로그인과 프로젝트는 ade.mode=app에만 있다.
@Component
class LayoutInfo(
    private val viewerSource: ObjectProvider<ViewerSource>,
    private val getProjects: ObjectProvider<GetProjects>,
) {
    val hasLogin: Boolean get() = viewerSource.ifAvailable != null

    val home: String get() = if (hasLogin) "/ui/projects" else "/ui/tasks"

    // 로그인한 사람의 GitHub 이름. 로그인이 없는 서버거나 아직 로그인하지 않았으면 null이다.
    val login: String? get() = viewer?.login

    // 로그인하기 전에는 갈 수 있는 화면이 없다.
    val showsMenu: Boolean get() = !hasLogin || login != null

    val menu: List<MenuItem>
        get() = MENU.filter { hasLogin || it.id != PROJECTS }.map { item ->
            // 프로젝트의 화면에서는 아래의 그 프로젝트를 고른 것으로 보여 준다.
            MenuItem(item.id, item.label, item.href, if (item.id == PROJECTS) path == item.href || path == "${item.href}/import" else isUnder(item.href))
        }

    // 보관한 것은 빼고 등록한 차례대로.
    val projects: List<MenuProject>
        get() = findProjects().let { found ->
            val marks: Map<ProjectId, ProjectMark> = ProjectMark.of(found)
            found.filter { it.state != ProjectState.ARCHIVED }.map { project -> marks.getValue(project.id).let { MenuProject(it, isUnder(it.href)) } }
        }

    // 저장소의 이름마다의 색. 여러 프로젝트의 작업을 함께 보여 줄 때 쓴다. 프로젝트가 없는 서버에서는 비어 있다.
    val marks: Map<String, ProjectMark> get() = ProjectMark.of(findProjects()).values.associateBy { it.fullName }

    // 읽지 못하면 비운다. DB가 멈춘 것을 알리는 화면도 이 틀을 쓴다.
    private fun findProjects(): List<Project> = try {
        viewer?.let { getProjects.ifAvailable?.execute(it) }.orEmpty()
    } catch (e: DataAccessException) {
        noProjects(e)
    } catch (e: TransactionException) {
        noProjects(e)
    }

    private val viewer: Viewer? get() = request?.let { viewerSource.ifAvailable?.findViewer(it.request) }

    private val request: ServletRequestAttributes? get() = RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes

    private val path: String get() = request?.request?.requestURI.orEmpty()

    private fun isUnder(href: String): Boolean = path == href || path.startsWith("$href/")

    private fun noProjects(e: Exception): List<Project> {
        log.warn("메뉴에 보여 줄 프로젝트를 읽지 못했다", e)
        return emptyList()
    }

    companion object {
        private val log: Logger = LoggerFactory.getLogger(LayoutInfo::class.java)
        private const val PROJECTS = "projects"
        private val MENU: List<MenuItem> = listOf(
            MenuItem(PROJECTS, "Projects", "/ui/projects"), MenuItem("tasks", "Tasks", "/ui/tasks"),
            MenuItem("analyses", "Analyses", "/ui/analyses"), MenuItem("agents", "Agents", "/ui/agents"),
        )
    }
}

class MenuItem(
    // 그림의 이름(icons.svg)이기도 하다.
    val id: String,
    val label: String,
    val href: String,
    val selected: Boolean = false,
)

class MenuProject(
    val mark: ProjectMark,
    val selected: Boolean,
)
