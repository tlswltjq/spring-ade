package com.ade.api.ui

import com.ade.ConditionalOnAppMode
import com.ade.application.ChooseOutsideReview
import com.ade.application.GetAutoMerge
import com.ade.application.GetAutoMergeResults
import com.ade.application.GetDecisionMaker
import com.ade.application.GetDefaultAgents
import com.ade.application.GetProjectSetup
import com.ade.application.PreviewAutoMerge
import com.ade.application.SaveAutoMerge
import com.ade.application.TurnOffAutoMerge
import com.ade.domain.AutoMergePolicy
import com.ade.domain.GitHubSite
import com.ade.domain.OutsideReview
import com.ade.domain.ProjectId
import com.ade.domain.ProjectSetup
import com.ade.domain.Viewer
import jakarta.servlet.http.HttpServletResponse
import java.time.Clock
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam

// 어떤 PR을 스스로 병합할지, 밖에서 연 PR을 어디까지 맡을지 정하고 바로 끄는 화면.
@Controller
@ConditionalOnAppMode
class AutoMergePageController(
    private val getProjectSetup: GetProjectSetup,
    private val getDefaultAgents: GetDefaultAgents,
    private val getAutoMerge: GetAutoMerge,
    private val saveAutoMerge: SaveAutoMerge,
    private val turnOffAutoMerge: TurnOffAutoMerge,
    private val chooseOutsideReview: ChooseOutsideReview,
    private val getDecisionMaker: GetDecisionMaker,
    private val getAutoMergeResults: GetAutoMergeResults,
    private val previewAutoMerge: PreviewAutoMerge,
    private val gitHubSite: GitHubSite,
    private val clock: Clock,
) {
    @GetMapping("/ui/projects/{id}/auto-merge")
    fun show(viewer: Viewer, @PathVariable id: String, model: Model): String = show(viewer, id, form = null, error = null, model)

    // 거절되면 적은 값을 그대로 두고 이유를 보여 준다.
    @PostMapping("/ui/projects/{id}/auto-merge")
    fun save(
        viewer: Viewer, @PathVariable id: String, @RequestParam version: Int, @RequestParam enabled: Boolean, @RequestParam goalOnly: Boolean?, @RequestParam scope: String?, @RequestParam reviewer: String, @RequestParam method: String,
        @RequestParam maxFiles: String, @RequestParam maxLines: String, @RequestParam protectedPaths: String, response: HttpServletResponse, model: Model,
    ): String {
        val form = AutoMergeForm(enabled, goalOnly, scope, reviewer, method, maxFiles, maxLines, protectedPaths)
        return try {
            saveAutoMerge.execute(viewer, ProjectId(id), form.toPolicy(version), keepsGoalOnly = goalOnly == null, keepsScope = scope == null)
            DONE
        } catch (e: RuntimeException) {
            response.status = ProjectRejection.codeOf(e).status.value()
            show(viewer, id, form, ProjectRejection.messageOf(e), model)
        }
    }

    // 고를 것 없이 지금의 규칙으로 켠다. 처음이면 기본값이다.
    @PostMapping("/ui/projects/{id}/auto-merge/on")
    fun turnOn(viewer: Viewer, @PathVariable id: String, @RequestParam version: Int, response: HttpServletResponse, model: Model): String = try {
        val policy: AutoMergePolicy = getAutoMerge.execute(viewer, ProjectId(id)).copy(enabled = true, version = version)
        saveAutoMerge.execute(viewer, ProjectId(id), policy)
        DONE
    } catch (e: RuntimeException) {
        response.status = ProjectRejection.codeOf(e).status.value()
        show(viewer, id, form = null, ProjectRejection.messageOf(e), model)
    }

    @PostMapping("/ui/projects/{id}/auto-merge/off")
    fun turnOff(viewer: Viewer, @PathVariable id: String, @RequestParam seen: Int?): String {
        turnOffAutoMerge.execute(viewer, ProjectId(id), seen)
        return DONE
    }

    @PostMapping("/ui/projects/{id}/auto-merge/outside")
    fun chooseOutside(viewer: Viewer, @PathVariable id: String, @RequestParam outside: OutsideReview, @RequestParam decisionMaker: String?, response: HttpServletResponse, model: Model): String = try {
        chooseOutsideReview.execute(viewer, ProjectId(id), outside, decisionMaker)
        "$DONE#outside"
    } catch (e: RuntimeException) {
        response.status = ProjectRejection.codeOf(e).status.value()
        show(viewer, id, form = null, ProjectRejection.messageOf(e), model)
    }

    // 규칙을 저장한 뒤에 늘어난 기본값의 보호 경로를 더한다. 나머지는 그대로 둔다.
    @PostMapping("/ui/projects/{id}/auto-merge/paths")
    fun addMissingPaths(viewer: Viewer, @PathVariable id: String, @RequestParam version: Int, response: HttpServletResponse, model: Model): String = try {
        val policy: AutoMergePolicy = getAutoMerge.execute(viewer, ProjectId(id))
        saveAutoMerge.execute(viewer, ProjectId(id), policy.copy(protectedPaths = policy.protectedPaths + policy.missingPaths, version = version))
        DONE
    } catch (e: RuntimeException) {
        response.status = ProjectRejection.codeOf(e).status.value()
        show(viewer, id, form = null, ProjectRejection.messageOf(e), model)
    }

    private fun show(viewer: Viewer, id: String, form: AutoMergeForm?, error: String?, model: Model): String {
        val setup: ProjectSetup = getProjectSetup.execute(viewer, ProjectId(id))
        val author: String? = setup.active?.settings?.agent ?: getDefaultAgents.execute().taskFor(setup.project.repository.name)
        model.addAttribute("page", AutoMergePage.of(setup, author, getAutoMerge.execute(viewer, ProjectId(id)), getDecisionMaker.execute(viewer, ProjectId(id)), form, getAutoMergeResults.execute(viewer, ProjectId(id)), previewAutoMerge.execute(viewer, ProjectId(id)), gitHubSite, Times(clock)))
        model.addAttribute("error", error)
        return "ui/project-auto-merge"
    }

    companion object {
        private const val DONE = "redirect:/ui/projects/{id}/auto-merge"
    }
}
