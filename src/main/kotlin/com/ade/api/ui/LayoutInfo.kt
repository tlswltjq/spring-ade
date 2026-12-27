package com.ade.api.ui

import com.ade.api.ViewerSource
import com.ade.application.GetInboxCount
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
import org.springframework.web.context.request.RequestAttributes
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

// 모든 화면의 왼쪽 메뉴에 보여 줄 것. templates/ui/layout.html이 읽는다. 로그인과 프로젝트는 ade.mode=app에만 있다.
@Component
class LayoutInfo(
    private val viewerSource: ObjectProvider<ViewerSource>,
    private val getProjects: ObjectProvider<GetProjects>,
    private val getInboxCount: GetInboxCount,
) {
    val hasLogin: Boolean get() = viewerSource.ifAvailable != null

    val home: String get() = if (hasLogin) "/ui/projects" else "/ui/tasks"

    // 로그인한 사람의 GitHub 이름. 로그인이 없는 서버거나 아직 로그인하지 않았으면 null이다.
    val login: String? get() = viewer?.login

    // 로그인하기 전에는 갈 수 있는 화면이 없다.
    val showsMenu: Boolean get() = !hasLogin || login != null

    val menu: List<MenuItem>
        get() = MENU.filter { hasLogin || it.id != PROJECTS }.map { item ->
            // 프로젝트의 화면에서는 아래의 그 프로젝트를 고른 것으로 보여 준다. 아래에 없으면(보관함, 가져오기, 옮기기) Projects다.
            MenuItem(item.id, item.label, item.href, if (item.id == PROJECTS) PROJECT_PAGES.any { isUnder(it) } && projects.none { it.selected } else isUnder(item.href))
        }

    // Inbox에 있는 할 일의 수. 없거나 읽지 못했으면 빈 글이다. refresh.js가 메뉴의 것도 새로 고친다.
    val inboxCount: String
        get() {
            val count: Int = request?.let { read(it, INBOX, 0) { getInboxCount.execute(viewer).total } } ?: 0
            return if (count == 0) "" else if (count > MAX_COUNT) "$MAX_COUNT+" else "$count"
        }

    // 보관한 것은 빼고 등록한 차례대로.
    val projects: List<MenuProject>
        get() = findProjects().let { found ->
            val marks: Map<ProjectId, ProjectMark> = ProjectMark.of(found)
            found.filter { it.state != ProjectState.ARCHIVED }.map { project -> marks.getValue(project.id).let { MenuProject(it, isUnder(it.href)) } }
        }

    // 프로젝트의 id마다의 색. 여러 프로젝트의 작업을 함께 보여 줄 때 쓴다. 프로젝트가 없는 서버에서는 비어 있다.
    val marks: Map<String, ProjectMark> get() = ProjectMark.of(findProjects()).mapKeys { it.key.value }

    private fun findProjects(): List<Project> = request?.let { read(it, FOUND, emptyList()) { viewer?.let { viewer -> getProjects.ifAvailable?.execute(viewer) }.orEmpty() } }.orEmpty()

    // 한 요청에서 한 번만 읽는다. 읽지 못하면 비운다. DB가 멈춘 것을 알리는 화면도 이 틀을 쓴다.
    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> read(attributes: RequestAttributes, name: String, empty: T, find: () -> T): T {
        (attributes.getAttribute(name, RequestAttributes.SCOPE_REQUEST) as T?)?.let { return it }
        val found: T = try {
            find()
        } catch (e: DataAccessException) {
            unreadable(e, empty)
        } catch (e: TransactionException) {
            unreadable(e, empty)
        }
        attributes.setAttribute(name, found, RequestAttributes.SCOPE_REQUEST)
        return found
    }

    private val viewer: Viewer? get() = request?.let { viewerSource.ifAvailable?.findViewer(it.request) }

    private val request: ServletRequestAttributes? get() = RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes

    private val path: String get() = request?.request?.requestURI.orEmpty()

    private fun isUnder(href: String): Boolean = path == href || path.startsWith("$href/")

    private fun <T> unreadable(e: Exception, empty: T): T {
        log.warn("메뉴에 보여 줄 것을 읽지 못했다", e)
        return empty
    }

    companion object {
        private val log: Logger = LoggerFactory.getLogger(LayoutInfo::class.java)
        private const val PROJECTS = "projects"
        private val PROJECT_PAGES: List<String> = listOf("/ui/projects", "/ui/migration", "/ui/installations")
        private val FOUND: String = "${LayoutInfo::class.java.name}.projects"
        private val INBOX: String = "${LayoutInfo::class.java.name}.inbox"
        private const val MAX_COUNT = 99
        private val MENU: List<MenuItem> = listOf(
            MenuItem(PROJECTS, "Projects", "/ui/projects"), MenuItem("inbox", "Inbox", InboxPage.PATH), MenuItem("tasks", "Tasks", "/ui/tasks"),
            MenuItem("analyses", "Analyses", "/ui/analyses"), MenuItem("agents", "Agents", "/ui/agents"),
        )

        // 이번 화면이 이미 센 할 일의 수를 메뉴에도 쓴다. 따로 세면 그사이 바뀌어 한 화면에서 어긋날 수 있다.
        fun countInbox(total: Int) {
            RequestContextHolder.getRequestAttributes()?.setAttribute(INBOX, total, RequestAttributes.SCOPE_REQUEST)
        }

        // 이번 요청의 메뉴에는 DB에서 읽는 것을 넣지 않는다.
        fun skipReads() {
            RequestContextHolder.getRequestAttributes()?.apply {
                setAttribute(FOUND, emptyList<Project>(), RequestAttributes.SCOPE_REQUEST)
                setAttribute(INBOX, 0, RequestAttributes.SCOPE_REQUEST)
            }
        }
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
