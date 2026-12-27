package com.ade.api.ui

import com.ade.ConditionalOnAppMode
import com.ade.application.ActivateProject
import com.ade.application.CancelVerification
import com.ade.application.GetDefaultAgents
import com.ade.application.GetProjectSetup
import com.ade.application.SaveProjectSettings
import com.ade.application.StartVerification
import com.ade.application.SuggestProjectSettings
import com.ade.domain.GitHubSite
import com.ade.domain.ProjectId
import com.ade.domain.ProjectSetup
import com.ade.domain.RevisionId
import com.ade.domain.SettingsSuggestion
import com.ade.domain.VerificationId
import com.ade.domain.Viewer
import jakarta.servlet.http.HttpServletResponse
import java.time.Clock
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
    // suggest면 저장소를 읽어 제안을 채워 둔다. 저장하지는 않는다.
    @GetMapping("/ui/projects/{id}/settings")
    fun show(
        viewer: Viewer, @PathVariable id: String, @RequestParam(defaultValue = "false") suggest: Boolean, @RequestParam(required = false) error: String?, model: Model,
    ): String {
        var problem: String? = ProjectRejection.find(error)
        val suggestion: SettingsSuggestion? = if (!suggest) null else try {
            suggestProjectSettings.execute(viewer, ProjectId(id))
        } catch (e: RuntimeException) {
            problem = "저장소를 읽지 못해 제안을 채우지 못했습니다. 직접 적거나 다시 제안을 받습니다. ${ProjectRejection.messageOf(e)}"
            null
        }
        // 제안을 받는 주소는 읽을 때마다 저장소를 새로 받으므로 스스로 새로 고치지 않는다.
        return show(viewer, id, form = null, suggestion, problem, refreshable = !suggest, model)
    }

    // 저장한 뒤 확인하는 곳으로 간다. 거절되면 적은 값을 그대로 두고 이유를 보여 준다.
    @PostMapping("/ui/projects/{id}/settings")
    fun save(viewer: Viewer, @PathVariable id: String, @RequestParam version: Int, @RequestParam fields: Map<String, String>, response: HttpServletResponse, model: Model): String {
        val form: SettingsForm = SettingsForm.read(fields)
        return try {
            saveProjectSettings.execute(viewer, ProjectId(id), form.toSettings(), version)
            "redirect:/ui/projects/{id}/settings#verification"
        } catch (e: RuntimeException) {
            val reason: String = ProjectRejection.messageOf(e)
            response.status = ProjectRejection.codeOf(e).status.value()
            show(viewer, id, form, suggestion = null, reason, refreshable = false, model)
        }
    }

    @PostMapping("/ui/projects/{id}/verifications")
    fun verify(viewer: Viewer, @PathVariable id: String, @RequestParam revisionId: String, redirect: RedirectAttributes): String =
        change(redirect) { startVerification.execute(viewer, ProjectId(id), RevisionId(revisionId)) }

    @PostMapping("/ui/projects/{id}/verifications/{verificationId}/cancel")
    fun cancel(viewer: Viewer, @PathVariable id: String, @PathVariable verificationId: String, redirect: RedirectAttributes): String =
        change(redirect) { cancelVerification.execute(viewer, ProjectId(id), VerificationId(verificationId)) }

    // 일을 맡기기 시작하면 첫 화면으로 간다.
    @PostMapping("/ui/projects/{id}/activate")
    fun activate(viewer: Viewer, @PathVariable id: String, @RequestParam revisionId: String, @RequestParam version: Int, redirect: RedirectAttributes): String =
        change(redirect, done = "redirect:/ui/projects/{id}") { activateProject.execute(viewer, ProjectId(id), RevisionId(revisionId), version) }

    // 화면을 연 뒤에 상태가 바뀌어 할 수 없게 됐으면 이유를 함께 보여 준다.
    private fun change(redirect: RedirectAttributes, done: String = SETTINGS, action: () -> Unit): String = try {
        action()
        done
    } catch (e: RuntimeException) {
        redirect.addAttribute("error", ProjectRejection.codeOf(e).code)
        SETTINGS
    }

    private fun show(viewer: Viewer, id: String, form: SettingsForm?, suggestion: SettingsSuggestion?, error: String?, refreshable: Boolean, model: Model): String {
        val setup: ProjectSetup = getProjectSetup.execute(viewer, ProjectId(id))
        val page: ProjectSettingsPage = ProjectSettingsPage.of(setup, getDefaultAgents.execute(), form ?: suggestion?.let { SettingsForm.of(it.settings, setup.latest?.settings) }, suggestion?.notes.orEmpty(), gitHubSite, Times(clock))
        model.addAttribute("page", page)
        model.addAttribute("error", error)
        // 확인이 끝나기를 기다릴 때만 스스로 새로 고친다. 저장하지 않은 값을 채워 둔 화면은 다시 읽으면 사라진다.
        model.addAttribute("live", refreshable && page.plan?.result?.running == true)
        return "ui/project-settings"
    }

    companion object {
        private const val SETTINGS = "redirect:/ui/projects/{id}/settings#verification"
    }
}
