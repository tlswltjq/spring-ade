package com.ade.api.ui

import com.ade.ConditionalOnAppMode
import com.ade.api.ErrorCode
import com.ade.api.ProjectWorkController
import com.ade.application.GetDefaultAgents
import com.ade.application.GetGoalBoard
import com.ade.application.GetGoalDetail
import com.ade.application.GetProjectOverview
import com.ade.application.GetProjectSetup
import com.ade.application.ReviseGoal
import com.ade.application.StartGoal
import com.ade.application.StopGoal
import com.ade.domain.GitHubSite
import com.ade.domain.GoalId
import com.ade.domain.InvalidGoalException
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
import org.springframework.web.servlet.mvc.support.RedirectAttributes

// 지시 하나를 적어 시작하고, 어디까지 왔는지 보고, 지시를 바꾸고, 멈추는 화면. 규칙은 API(GoalController)와 같다. 질문의 답은 InquiryPageController가 받는다.
@Controller
@ConditionalOnAppMode
class GoalPageController(
    private val startGoal: StartGoal,
    private val stopGoal: StopGoal,
    private val reviseGoal: ReviseGoal,
    private val getGoalDetail: GetGoalDetail,
    private val getGoalBoard: GetGoalBoard,
    private val getDefaultAgents: GetDefaultAgents,
    private val getProjectOverview: GetProjectOverview,
    private val getProjectSetup: GetProjectSetup,
    private val gitHubSite: GitHubSite,
    private val clock: Clock,
) {
    // 같은 화면에서 두 번 보내도 key가 같아 하나만 시작하고 같은 화면으로 간다.
    @PostMapping("/ui/projects/{id}/goals")
    fun start(viewer: Viewer, @PathVariable id: String, @RequestParam(defaultValue = "") key: String, @RequestParam(defaultValue = "") instruction: String, response: HttpServletResponse, model: Model): String = try {
        val goal: GoalId = startGoal.execute(viewer, ProjectId(id), ProjectWorkController.readKey(key), fromTextarea(instruction) ?: throw InvalidGoalException()).goal.id
        "redirect:${GoalLink.href(ProjectId(id), goal)}"
    } catch (e: RuntimeException) {
        reject(viewer, ProjectId(id), e, key, instruction, response, model)
    }

    // error는 바로 앞에 누른 버튼이 거절된 이유(ErrorCode)다. 아는 코드만 보여 준다.
    @GetMapping("/ui/projects/{id}/goals/{goalId}")
    fun show(viewer: Viewer, @PathVariable id: String, @PathVariable goalId: String, @RequestParam(required = false) error: String?, model: Model): String {
        model.addAttribute("page", GoalPage.of(getGoalDetail.execute(viewer, ProjectId(id), GoalId(goalId)), gitHubSite, Times(clock)))
        model.addAttribute("error", ProjectRejection.find(error))
        return "ui/goal"
    }

    // {id}와 {goalId}는 Spring이 이 요청의 주소에 있던 값으로 채운다.
    @PostMapping("/ui/projects/{id}/goals/{goalId}/stop")
    fun stop(viewer: Viewer, @PathVariable id: String, @PathVariable goalId: String, redirect: RedirectAttributes): String =
        change(redirect) { stopGoal.execute(viewer, ProjectId(id), GoalId(goalId)) }

    @PostMapping("/ui/projects/{id}/goals/{goalId}/instructions")
    fun revise(viewer: Viewer, @PathVariable id: String, @PathVariable goalId: String, @RequestParam(defaultValue = "") instruction: String, redirect: RedirectAttributes): String =
        change(redirect) { reviseGoal.execute(viewer, ProjectId(id), GoalId(goalId), fromTextarea(instruction) ?: throw InvalidGoalException()) }

    private fun change(redirect: RedirectAttributes, work: () -> Unit): String {
        try {
            work()
        } catch (e: RuntimeException) {
            val errorCode: ErrorCode = ProjectRejection.codeOf(e).takeIf { it != ErrorCode.GOAL_NOT_FOUND } ?: throw e
            redirect.addAttribute("error", errorCode.code)
        }
        return "redirect:/ui/projects/{id}/goals/{goalId}"
    }

    // 적은 것을 그대로 두고 이유를 보여 준다. 시작하지 않았으므로 key도 그대로 쓴다. 다만 이미 다른 내용으로 쓴 key면 새로 만들어, 다시 누르면 시작할 수 있게 한다.
    private fun reject(viewer: Viewer, id: ProjectId, e: RuntimeException, key: String, instruction: String, response: HttpServletResponse, model: Model): String {
        val errorCode: ErrorCode = ProjectRejection.codeOf(e)
        val isReused: Boolean = errorCode == ErrorCode.SUBMISSION_KEY_REUSED
        val input: GoalInput = if (isReused || errorCode == ErrorCode.SUBMISSION_KEY_REQUIRED) GoalInput(instruction, unsent = true) else GoalInput(instruction, key, unsent = true)
        response.status = errorCode.status.value()
        model.addAttribute("page", ProjectOverviewPage.of(getProjectOverview.execute(viewer, id), getProjectSetup.execute(viewer, id), getGoalBoard.execute(viewer, id), input, getDefaultAgents.execute(), gitHubSite, Times(clock)))
        model.addAttribute("error", if (isReused) "이 화면에서 이미 다른 내용으로 시작했습니다. 아래에서 그 목표를 확인하고, 새로 시작하려면 '시작'을 한 번 더 눌러 주세요." else ProjectRejection.messageOf(e))
        // 이 화면의 주소는 다시 읽을 수 없으므로 스스로 새로 고치지 않는다.
        model.addAttribute("live", false)
        return "ui/project"
    }
}
