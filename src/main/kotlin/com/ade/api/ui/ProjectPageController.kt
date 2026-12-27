package com.ade.api.ui

import com.ade.ConditionalOnAppMode
import com.ade.application.ArchiveProject
import com.ade.application.GetDefaultAgents
import com.ade.application.GetGoalBoard
import com.ade.application.GetInstallations
import com.ade.application.GetOngoingGoals
import com.ade.application.GetOngoingTasks
import com.ade.application.GetProjectBoard
import com.ade.application.GetProjectOverview
import com.ade.application.GetProjectSetup
import com.ade.application.GetRecheckResult
import com.ade.application.GetRepositoryCandidates
import com.ade.application.PauseProject
import com.ade.application.PreviewMigration
import com.ade.application.RecheckProject
import com.ade.application.RegisterProject
import com.ade.application.RestoreProject
import com.ade.application.ResumeProject
import com.ade.domain.GitHubInstallation
import com.ade.domain.GitHubSite
import com.ade.domain.InstallationStatus
import com.ade.domain.OngoingWork
import com.ade.domain.ProjectId
import com.ade.domain.ProjectRegistration
import com.ade.domain.RecheckId
import com.ade.domain.RepositoryCandidates
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import java.time.Clock
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.servlet.mvc.support.RedirectAttributes

// 프로젝트의 목록과 첫 화면, 저장소를 가져오는 화면. 이슈와 작업은 ProjectWorkPageController, 설정은 ProjectSettingsPageController에 있다.
@Controller
@ConditionalOnAppMode
class ProjectPageController(
    private val getProjectBoard: GetProjectBoard,
    private val getOngoingTasks: GetOngoingTasks,
    private val getOngoingGoals: GetOngoingGoals,
    private val getProjectOverview: GetProjectOverview,
    private val getProjectSetup: GetProjectSetup,
    private val getGoalBoard: GetGoalBoard,
    private val getDefaultAgents: GetDefaultAgents,
    private val getInstallations: GetInstallations,
    private val getRepositoryCandidates: GetRepositoryCandidates,
    private val registerProject: RegisterProject,
    private val pauseProject: PauseProject,
    private val resumeProject: ResumeProject,
    private val archiveProject: ArchiveProject,
    private val restoreProject: RestoreProject,
    private val recheckProject: RecheckProject,
    private val getRecheckResult: GetRecheckResult,
    private val previewMigration: PreviewMigration,
    private val gitHubSite: GitHubSite,
    private val clock: Clock,
) {
    @GetMapping("/ui/projects")
    fun list(viewer: Viewer, model: Model): String {
        val work: OngoingWork = getOngoingTasks.execute(viewer)
        LayoutInfo.countInbox(work.inbox.counts.total)
        model.addAttribute("page", ProjectListPage.of(getProjectBoard.execute(viewer), work, getOngoingGoals.execute(viewer), hasOldRecords = previewMigration.execute(viewer, emptyList()).unmapped.isNotEmpty(), gitHubSite, Times(clock)))
        return "ui/projects"
    }

    // 고른 설치의 저장소를 보여 준다. 고르지 않았으면 쓸 수 있는 첫 설치다. page는 1부터 센다.
    @GetMapping("/ui/projects/import")
    fun showImport(
        viewer: Viewer, token: UserToken,
        @RequestParam(required = false) installation: Long?, @RequestParam(defaultValue = "") q: String, @RequestParam(defaultValue = "1") page: Int,
        @RequestParam(required = false) error: String?, model: Model,
    ): String {
        var installations: List<GitHubInstallation> = emptyList()
        var chosen: GitHubInstallation? = null
        var candidates: RepositoryCandidates? = null
        var failure: String? = null
        try {
            installations = getInstallations.execute(viewer, token).filter { it.status != InstallationStatus.REMOVED }
            chosen = if (installation == null) installations.find { it.status == InstallationStatus.ACTIVE } ?: installations.firstOrNull() else installations.find { it.id == installation }
            if (chosen?.status == InstallationStatus.ACTIVE) candidates = getRepositoryCandidates.execute(viewer, token, chosen.id, q.trim().ifEmpty { null }, maxOf(page, 1))
        } catch (e: RuntimeException) {
            // GitHub에 닿지 않아도 화면은 열어, 다시 해 볼 수 있게 한다.
            failure = ProjectRejection.messageOf(e)
        }
        model.addAttribute("page", ProjectImportPage.of(installations, chosen, q.trim(), candidates, failure, gitHubSite))
        model.addAttribute("error", ProjectRejection.find(error))
        return "ui/project-import"
    }

    // 새로 등록했으면 바로 설정을 제안해 준다. 이미 등록했으면 그 프로젝트를 연다.
    @PostMapping("/ui/projects/import")
    fun import(viewer: Viewer, token: UserToken, @RequestParam installationId: Long, @RequestParam repositoryId: Long, redirect: RedirectAttributes): String = try {
        val registration: ProjectRegistration = registerProject.execute(viewer, token, installationId, repositoryId)
        "redirect:/ui/projects/${registration.project.id.value}${if (registration.created) "/settings" else ""}"
    } catch (e: RuntimeException) {
        redirect.addAttribute("installation", installationId)
        redirect.addAttribute("error", ProjectRejection.codeOf(e).code)
        "redirect:/ui/projects/import"
    }

    // error는 바로 앞에 누른 버튼이 거절된 이유(ErrorCode)다. 아는 코드만 보여 준다. rechecked는 바로 앞에 권한을 다시 확인한 것(RecheckId)이다. 스스로 새로 고쳐도 결과가 남게 주소에 둔다.
    @GetMapping("/ui/projects/{id}")
    fun show(viewer: Viewer, @PathVariable id: String, @RequestParam(required = false) error: String?, @RequestParam(required = false) rechecked: String?, model: Model): String {
        model.addAttribute("page", ProjectOverviewPage.of(getProjectOverview.execute(viewer, ProjectId(id)), getProjectSetup.execute(viewer, ProjectId(id)), getGoalBoard.execute(viewer, ProjectId(id)), GoalInput(), getDefaultAgents.execute(), gitHubSite, Times(clock)))
        model.addAttribute("error", ProjectRejection.find(error))
        model.addAttribute("recheck", RecheckId.parse(rechecked)?.let { RecheckNotice.of(getRecheckResult.execute(viewer, ProjectId(id), it)) })
        return "ui/project"
    }

    // version은 화면을 열 때의 것이다. 그사이 바뀌었으면 바꾸지 않고 이유를 보여 준다.
    @PostMapping("/ui/projects/{id}/pause")
    fun pause(viewer: Viewer, @PathVariable id: String, @RequestParam version: Int, redirect: RedirectAttributes): String = change(redirect) { pauseProject.execute(viewer, ProjectId(id), version) }

    @PostMapping("/ui/projects/{id}/resume")
    fun resume(viewer: Viewer, @PathVariable id: String, @RequestParam version: Int, redirect: RedirectAttributes): String = change(redirect) { resumeProject.execute(viewer, ProjectId(id), version) }

    @PostMapping("/ui/projects/{id}/archive")
    fun archive(viewer: Viewer, @PathVariable id: String, @RequestParam version: Int, redirect: RedirectAttributes): String = change(redirect) { archiveProject.execute(viewer, ProjectId(id), version) }

    @PostMapping("/ui/projects/{id}/restore")
    fun restore(viewer: Viewer, @PathVariable id: String, redirect: RedirectAttributes): String = change(redirect) { restoreProject.execute(viewer, ProjectId(id)) }

    @PostMapping("/ui/projects/{id}/recheck")
    fun recheck(viewer: Viewer, @PathVariable id: String, redirect: RedirectAttributes): String = change(redirect) { redirect.addAttribute("rechecked", recheckProject.execute(viewer, ProjectId(id)).value) }

    // 바꾼 뒤 그 프로젝트의 첫 화면으로 돌아간다. {id}는 Spring이 이 요청의 주소에 있던 값으로 채운다.
    private fun change(redirect: RedirectAttributes, action: () -> Unit): String {
        try {
            action()
        } catch (e: RuntimeException) {
            redirect.addAttribute("error", ProjectRejection.codeOf(e).code)
        }
        return "redirect:/ui/projects/{id}"
    }
}
