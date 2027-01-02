package com.ade.api.ui

import com.ade.api.ErrorCode
import com.ade.application.AcceptNoChange
import com.ade.application.CancelBlockedTasks
import com.ade.application.CancelTask
import com.ade.application.DismissTask
import com.ade.application.GetTask
import com.ade.application.GetTaskBoard
import com.ade.application.GetUnfinished
import com.ade.application.RetryTask
import com.ade.domain.GitHubSite
import com.ade.domain.ProjectNotFoundException
import org.springframework.beans.factory.ObjectProvider
import com.ade.domain.TaskFilter
import com.ade.domain.TaskId
import com.ade.domain.TaskStage
import com.ade.domain.Viewer
import java.time.Clock
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.servlet.mvc.support.RedirectAttributes

// 작업의 화면. HTML은 templates/ui에 있다.
@Controller
class TaskPageController(
    private val getTaskBoard: GetTaskBoard,
    private val getTask: GetTask,
    private val cancelTask: CancelTask,
    private val cancelBlockedTasks: CancelBlockedTasks,
    private val retryTask: RetryTask,
    private val dismissTask: DismissTask,
    private val acceptNoChange: AcceptNoChange,
    private val layoutInfo: LayoutInfo,
    private val gitHubSite: GitHubSite,
    private val clock: Clock,
    // ade.mode=app에만 있다.
    private val getUnfinished: ObjectProvider<GetUnfinished>,
) {
    // 프로젝트에 속하지 않은 작업에는 보관 기록이 없다.
    private fun hasUnfinished(viewer: Viewer?, id: TaskId): Boolean {
        val get: GetUnfinished = getUnfinished.ifAvailable ?: return false
        return try {
            viewer != null && get.execute(viewer, id).isNotEmpty()
        } catch (e: ProjectNotFoundException) {
            false
        }
    }

    // page는 1부터 센다. 없는 저장소면 빈 목록이고, 없는 쪽이면 첫 쪽이다.
    @GetMapping("/ui/tasks")
    fun list(
        @RequestParam(required = false) repo: String?,
        @RequestParam(required = false) stage: TaskStage?,
        @RequestParam(defaultValue = "1") page: Int,
        viewer: Viewer?,
        model: Model,
    ): String {
        val shown: TaskListPage = readShownPage(page, { it.tasks.isEmpty() }) {
            val filter = TaskFilter(repo?.ifBlank { null }, stage, it)
            TaskListPage.of(getTaskBoard.execute(viewer, filter), filter, gitHubSite, Times(clock))
        }
        model.addAttribute("page", shown)
        return "ui/tasks"
    }

    // back은 돌아갈 목록이다. link마다 붙이지 않고, 처음 열 때 어디서 왔는지(Referer) 보고 주소에 적는다. 새로 고치거나 새 tab에서 열어도 남는다.
    // error는 바로 앞에 누른 버튼이 거절된 이유(ErrorCode)다. 아는 코드만 보여 준다.
    @GetMapping("/ui/tasks/{id}")
    fun show(
        @PathVariable id: String,
        @RequestParam(required = false) back: String?,
        @RequestParam(required = false) error: String?,
        @RequestHeader(HttpHeaders.REFERER, required = false) referer: String?,
        @RequestHeader(HttpHeaders.HOST, required = false) host: String?,
        viewer: Viewer?,
        model: Model,
    ): String {
        if (back == null && error == null) ReturnLink.before(referer, host, id)?.let { return "redirect:${it.detailOf(id)}" }
        model.addAttribute("task", TaskDetailPage.of(getTask.execute(TaskId(id), viewer), gitHubSite, Times(clock), ReturnLink.of(back), layoutInfo.hasLogin))
        model.addAttribute("error", ErrorCode.entries.find { it.code == error }?.detail)
        model.addAttribute("unfinishedHref", "/ui/tasks/$id/unfinished".takeIf { hasUnfinished(viewer, TaskId(id)) })
        return "ui/task"
    }

    // back은 버튼이 있던 화면이다. 없으면 그 작업의 화면이다.
    @PostMapping("/ui/tasks/{id}/cancel")
    fun cancel(@PathVariable id: String, @RequestParam(required = false) back: String?, viewer: Viewer?, redirect: RedirectAttributes): String =
        change(back, redirect) { cancelTask.execute(TaskId(id), viewer) }

    @PostMapping("/ui/tasks/{id}/retry")
    fun retry(@PathVariable id: String, @RequestParam(required = false) back: String?, viewer: Viewer?, redirect: RedirectAttributes): String =
        change(back, redirect) { retryTask.execute(TaskId(id), viewer) }

    @PostMapping("/ui/tasks/{id}/dismiss")
    fun dismiss(@PathVariable id: String, @RequestParam(required = false) back: String?, viewer: Viewer?, redirect: RedirectAttributes): String =
        change(back, redirect) { dismissTask.execute(TaskId(id), viewer) }

    @PostMapping("/ui/tasks/{id}/accept")
    fun accept(@PathVariable id: String, @RequestParam(required = false) back: String?, viewer: Viewer?, redirect: RedirectAttributes): String =
        change(back, redirect) { acceptNoChange.execute(TaskId(id), viewer) }

    // 이 작업이 멈춰 시작하지 못하는 작업을 모두 취소한다.
    @PostMapping("/ui/tasks/{id}/cancel-blocked")
    fun cancelBlocked(@PathVariable id: String, @RequestParam(required = false) back: String?, viewer: Viewer?, redirect: RedirectAttributes): String =
        change(back, redirect) { cancelBlockedTasks.execute(TaskId(id), viewer) }

    // 바꾼 뒤 버튼이 있던 화면으로 돌아간다. 화면을 연 뒤에 상태가 바뀌어 할 수 없게 됐으면 이유를 함께 보여 준다.
    private fun change(back: String?, redirect: RedirectAttributes, action: () -> Unit): String {
        try {
            action()
        } catch (e: RuntimeException) {
            val errorCode: ErrorCode = ErrorCode.of(e)?.takeIf { it != ErrorCode.TASK_NOT_FOUND } ?: throw e
            redirect.addAttribute("error", errorCode.code)
        }
        // {id}는 Spring이 이 요청의 주소에 있던 값으로 채운다.
        return "redirect:${ScreenPath.of(back) ?: "/ui/tasks/{id}"}"
    }
}
