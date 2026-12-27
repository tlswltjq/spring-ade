package com.ade.api.ui

import com.ade.ConditionalOnAppMode
import com.ade.api.ErrorCode
import com.ade.api.ProjectWorkController
import com.ade.application.GetProjectIssue
import com.ade.application.GetProjectIssues
import com.ade.application.GetProjectPullRequests
import com.ade.application.GetProjectTasks
import com.ade.application.SubmitProjectAnalysis
import com.ade.application.SubmitProjectTask
import com.ade.domain.GitHubSite
import com.ade.domain.ProjectId
import com.ade.domain.TaskId
import com.ade.domain.TaskStage
import com.ade.domain.Viewer
import jakarta.servlet.http.HttpServletResponse
import java.time.Clock
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam

// 프로젝트의 이슈와 거기서 일을 맡기는 화면, 작업과 PR의 목록. 규칙은 API(ProjectWorkController)와 같다.
@Controller
@ConditionalOnAppMode
class ProjectWorkPageController(
    private val getProjectIssues: GetProjectIssues,
    private val getProjectIssue: GetProjectIssue,
    private val getProjectTasks: GetProjectTasks,
    private val getProjectPullRequests: GetProjectPullRequests,
    private val submitProjectTask: SubmitProjectTask,
    private val submitProjectAnalysis: SubmitProjectAnalysis,
    private val gitHubSite: GitHubSite,
    private val clock: Clock,
) {
    // page는 1부터 센다. 아래도 같다. 작업과 PR의 목록은 없는 쪽이면 첫 쪽을 보여 준다.
    @GetMapping("/ui/projects/{id}/issues")
    fun issues(viewer: Viewer, @PathVariable id: String, @RequestParam(defaultValue = "1") page: Int, model: Model): String {
        model.addAttribute("page", ProjectIssuesPage.of(getProjectIssues.execute(viewer, ProjectId(id), maxOf(page, 1) - 1), gitHubSite, Times(clock)))
        return "ui/project-issues"
    }

    @GetMapping("/ui/projects/{id}/issues/{number}")
    fun issue(viewer: Viewer, @PathVariable id: String, @PathVariable number: Int, model: Model): String = showIssue(viewer, id, number, WorkInput(), model)

    @GetMapping("/ui/projects/{id}/tasks")
    fun tasks(viewer: Viewer, @PathVariable id: String, @RequestParam(required = false) stage: TaskStage?, @RequestParam(defaultValue = "1") page: Int, model: Model): String {
        val shown: ProjectTasksPage = readShownPage(page, { it.table.tasks.isEmpty() }) { ProjectTasksPage.of(getProjectTasks.execute(viewer, ProjectId(id), stage, it), gitHubSite, Times(clock)) }
        model.addAttribute("page", shown)
        return "ui/project-tasks"
    }

    @GetMapping("/ui/projects/{id}/pulls")
    fun pullRequests(viewer: Viewer, @PathVariable id: String, @RequestParam(defaultValue = "1") page: Int, model: Model): String {
        val shown: ProjectPullRequestsPage = readShownPage(page, { it.pullRequests.isEmpty() }) { ProjectPullRequestsPage.of(getProjectPullRequests.execute(viewer, ProjectId(id), it), gitHubSite, Times(clock)) }
        model.addAttribute("page", shown)
        return "ui/project-pulls"
    }

    // 맡기면 그 작업의 화면으로 간다. 이슈의 목록에서 맡겼으면(list는 보던 쪽) 목록으로 돌아가 다음 이슈를 고르게 한다. 같은 화면에서 두 번 보내도 key가 같아 한 번만 접수하고 같은 작업으로 간다.
    @PostMapping("/ui/projects/{id}/issues/{number}/tasks")
    fun submitTask(viewer: Viewer, @PathVariable id: String, @PathVariable number: Int, form: TaskInput, @RequestParam(required = false) list: Int?, response: HttpServletResponse, model: Model): String = try {
        val task: TaskId = submitProjectTask.execute(viewer, ProjectId(id), ProjectWorkController.readKey(form.key), form.toBody(number).toRequest()).task.id
        if (list == null) "redirect:/ui/tasks/${task.value}" else "redirect:/ui/projects/{id}/issues?page=$list#issue-$number"
    } catch (e: RuntimeException) {
        reject(viewer, id, number, e, form.key, response, model) { WorkInput(task = form, key = it) }
    }

    @PostMapping("/ui/projects/{id}/issues/{number}/analyses")
    fun submitAnalysis(
        viewer: Viewer, @PathVariable id: String, @PathVariable number: Int, @RequestParam(defaultValue = "") key: String, @RequestParam(defaultValue = "") agent: String, response: HttpServletResponse, model: Model,
    ): String = try {
        val issue: Int = ProjectWorkController.readIssueNumber(number)
        "redirect:/ui/analyses/${submitProjectAnalysis.execute(viewer, ProjectId(id), ProjectWorkController.readKey(key), issue, agent.ifEmpty { null }).analysis.id.value}"
    } catch (e: RuntimeException) {
        reject(viewer, id, number, e, key, response, model) { WorkInput(analyst = agent, key = it) }
    }

    // 적은 값을 그대로 두고 이유를 보여 준다. 접수하지 않았으므로 key도 그대로 쓴다. 다만 그 key가 이미 다른 내용으로 쓰였으면 새로 만들어, 다시 누르면 맡길 수 있게 한다.
    private fun reject(viewer: Viewer, id: String, number: Int, e: RuntimeException, key: String, response: HttpServletResponse, model: Model, input: (String) -> WorkInput): String {
        val errorCode: ErrorCode = ProjectRejection.codeOf(e)
        response.status = errorCode.status.value()
        model.addAttribute("error", ProjectRejection.messageOf(e))
        val isUsable: Boolean = errorCode != ErrorCode.SUBMISSION_KEY_REUSED && errorCode != ErrorCode.SUBMISSION_KEY_REQUIRED
        return showIssue(viewer, id, number, input(if (isUsable) key else WorkInput().key), model)
    }

    private fun showIssue(viewer: Viewer, id: String, number: Int, input: WorkInput, model: Model): String {
        model.addAttribute("page", ProjectIssuePage.of(getProjectIssue.execute(viewer, ProjectId(id), number), input, gitHubSite, Times(clock)))
        return "ui/project-issue"
    }
}
