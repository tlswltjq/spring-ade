package com.ade.api.ui

import com.ade.ConditionalOnAppMode
import com.ade.api.ErrorCode
import com.ade.application.ActivateProject
import com.ade.application.CancelVerification
import com.ade.application.GetDefaultAgents
import com.ade.application.GetProjectSetup
import com.ade.application.SaveProjectSettings
import com.ade.application.StartVerification
import com.ade.application.SuggestProjectSettings
import com.ade.domain.GitHubSite
import com.ade.domain.ProjectId
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectSetup
import com.ade.domain.ProjectState
import com.ade.domain.RevisionId
import com.ade.domain.SettingsSuggestion
import com.ade.domain.VerificationId
import com.ade.domain.Viewer
import jakarta.servlet.http.HttpServletResponse
import java.time.Clock
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.servlet.mvc.support.RedirectAttributes

// 프로젝트의 설정을 고치고, 도는지 확인하고, 그 설정으로 일을 맡기기 시작하는 화면.
@Controller
@ConditionalOnAppMode
class ProjectSettingsPageController(
    private val getProjectSetup: GetProjectSetup,
    private val getDefaultAgents: GetDefaultAgents,
    private val suggestProjectSettings: SuggestProjectSettings,
    private val saveProjectSettings: SaveProjectSettings,
    private val startVerification: StartVerification,
    private val cancelVerification: CancelVerification,
    private val activateProject: ActivateProject,
    private val gitHubSite: GitHubSite,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // suggest면 저장소의 branch를 읽어 제안을 채워 둔다. 저장하지는 않는다. 새 프로젝트는 시키지 않아도 채운다.
    @GetMapping("/ui/projects/{id}/settings")
    fun show(
        viewer: Viewer, @PathVariable id: String, @RequestParam(defaultValue = "false") suggest: Boolean, @RequestParam(required = false) branch: String?,
        @RequestParam(required = false) error: String?, model: Model,
    ): String {
        val setup: ProjectSetup = getProjectSetup.execute(viewer, ProjectId(id))
        val suggesting: Boolean = suggest || setup.latest == null && setup.project.state == ProjectState.DRAFT
        var problem: String? = ProjectRejection.find(error)
        val suggestion: SettingsSuggestion? = if (!suggesting) null else try {
            suggestProjectSettings.execute(viewer, ProjectId(id), branch)
        } catch (e: RuntimeException) {
            problem = "저장소를 읽지 못해 제안을 채우지 못했습니다. 직접 적거나 다시 읽습니다. ${reasonOf(e)}"
            null
        }
        // 제안을 받는 주소는 읽을 때마다 저장소를 새로 받으므로 스스로 새로 고치지 않는다.
        return show(setup, form = null, suggestion, problem, refreshable = !suggesting, model)
    }

    // 저장하고, 확인을 맡긴다. apply면 통과한 뒤 그 설정으로 일을 맡기 시작하게 한다. 거절되면 적은 값을 그대로 두고 이유를 보여 준다.
    @PostMapping("/ui/projects/{id}/settings")
    fun save(viewer: Viewer, @PathVariable id: String, @RequestParam version: Int, @RequestParam(defaultValue = "true") apply: Boolean, @RequestParam fields: Map<String, String>, response: HttpServletResponse, model: Model): String {
        val form: SettingsForm = SettingsForm.read(fields)
        return try {
            val revision: ProjectRevision = saveProjectSettings.execute(viewer, ProjectId(id), form.toSettings(), version)
            startVerification.execute(viewer, ProjectId(id), revision.id, activate = apply)
            // 처음 시작하는 것이면 첫 화면에서 기다린다. 통과하면 거기서 바로 이슈를 고른다.
            if (revision.number == 1) OVERVIEW else SETTINGS
        } catch (e: RuntimeException) {
            val reason: String = ProjectRejection.messageOf(e)
            response.status = ProjectRejection.codeOf(e).status.value()
            show(getProjectSetup.execute(viewer, ProjectId(id)), form, suggestion = null, reason, refreshable = false, model)
        }
    }

    @PostMapping("/ui/projects/{id}/verifications")
    fun verify(viewer: Viewer, @PathVariable id: String, @RequestParam revisionId: String, @RequestParam(defaultValue = "true") apply: Boolean, redirect: RedirectAttributes): String =
        change(redirect) { startVerification.execute(viewer, ProjectId(id), RevisionId(revisionId), activate = apply) }

    @PostMapping("/ui/projects/{id}/verifications/{verificationId}/cancel")
    fun cancel(viewer: Viewer, @PathVariable id: String, @PathVariable verificationId: String, redirect: RedirectAttributes): String =
        change(redirect) { cancelVerification.execute(viewer, ProjectId(id), VerificationId(verificationId)) }

    // 일을 맡기기 시작하면 첫 화면으로 간다.
    @PostMapping("/ui/projects/{id}/activate")
    fun activate(viewer: Viewer, @PathVariable id: String, @RequestParam revisionId: String, @RequestParam version: Int, redirect: RedirectAttributes): String =
        change(redirect, done = OVERVIEW) { activateProject.execute(viewer, ProjectId(id), RevisionId(revisionId), version) }

    // 화면을 연 뒤에 상태가 바뀌어 할 수 없게 됐으면 이유를 함께 보여 준다.
    private fun change(redirect: RedirectAttributes, done: String = SETTINGS, action: () -> Unit): String = try {
        action()
        done
    } catch (e: RuntimeException) {
        redirect.addAttribute("error", ProjectRejection.codeOf(e).code)
        SETTINGS
    }

    // 새 프로젝트는 이 화면에서만 시작한다. 모르는 오류로 읽지 못해도 직접 적을 수 있게 화면은 연다.
    private fun reasonOf(e: RuntimeException): String {
        if (ErrorCode.of(e) != null) return ProjectRejection.messageOf(e)
        log.error("저장소를 읽어 설정을 제안하지 못했다", e)
        return "까닭은 서버의 로그에 있습니다."
    }

    private fun show(setup: ProjectSetup, form: SettingsForm?, suggestion: SettingsSuggestion?, error: String?, refreshable: Boolean, model: Model): String {
        val page: ProjectSettingsPage = ProjectSettingsPage.of(setup, getDefaultAgents.execute(), form, suggestion, gitHubSite, Times(clock))
        model.addAttribute("page", page)
        model.addAttribute("error", error)
        // 확인이 끝나기를 기다릴 때만 스스로 새로 고친다. 저장하지 않은 값을 채워 둔 화면은 다시 읽으면 사라진다.
        model.addAttribute("live", refreshable && page.plan?.result?.running == true)
        return "ui/project-settings"
    }

    companion object {
        private const val OVERVIEW = "redirect:/ui/projects/{id}"
        private const val SETTINGS = "redirect:/ui/projects/{id}/settings#verification"
    }
}
