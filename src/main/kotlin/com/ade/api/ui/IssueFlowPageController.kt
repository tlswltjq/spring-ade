package com.ade.api.ui

import com.ade.ConditionalOnAppMode
import com.ade.application.ChooseIssueFlow
import com.ade.application.GetIssueFlow
import com.ade.domain.GitHubSite
import com.ade.domain.IssueFlowMode
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import jakarta.servlet.http.HttpServletResponse
import java.time.Clock
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam

// 새 이슈를 어디까지 자동으로 처리할지 정하고, 최근에 분류한 이슈를 보는 화면.
@Controller
@ConditionalOnAppMode
class IssueFlowPageController(
    private val getIssueFlow: GetIssueFlow,
    private val chooseIssueFlow: ChooseIssueFlow,
    private val gitHubSite: GitHubSite,
    private val clock: Clock,
) {
    @GetMapping("/ui/projects/{id}/triage")
    fun show(viewer: Viewer, @PathVariable id: String, model: Model): String = show(viewer, id, chosen = null, error = null, model)

    // 거절되면 고른 값을 그대로 두고 이유를 보여 준다.
    @PostMapping("/ui/projects/{id}/triage")
    fun choose(viewer: Viewer, @PathVariable id: String, @RequestParam mode: IssueFlowMode, response: HttpServletResponse, model: Model): String = try {
        chooseIssueFlow.execute(viewer, ProjectId(id), mode)
        "redirect:/ui/projects/{id}/triage"
    } catch (e: RuntimeException) {
        response.status = ProjectRejection.codeOf(e).status.value()
        show(viewer, id, mode, ProjectRejection.messageOf(e), model)
    }

    private fun show(viewer: Viewer, id: String, chosen: IssueFlowMode?, error: String?, model: Model): String {
        model.addAttribute("page", IssueFlowPage.of(getIssueFlow.execute(viewer, ProjectId(id)), chosen, gitHubSite, Times(clock)))
        model.addAttribute("error", error)
        return "ui/project-triage"
    }
}
