package com.ade.api.ui

import com.ade.application.GetTaskBoard
import com.ade.domain.TaskFilter
import com.ade.domain.TaskStage
import java.time.Clock
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam

// 작업의 화면. HTML은 templates/ui에 있다.
@Controller
class TaskPageController(
    private val getTaskBoard: GetTaskBoard,
    private val clock: Clock,
) {
    @GetMapping("/", "/ui")
    fun home(): String = "redirect:/ui/tasks"

    // page는 1부터 센다. 없는 저장소면 빈 목록이다.
    @GetMapping("/ui/tasks")
    fun list(
        @RequestParam(required = false) repo: String?,
        @RequestParam(required = false) stage: TaskStage?,
        @RequestParam(defaultValue = "1") page: Int,
        model: Model,
    ): String {
        val filter = TaskFilter(repo?.ifBlank { null }, stage, maxOf(page, 1) - 1)
        model.addAttribute("page", TaskListPage.of(getTaskBoard.execute(filter), filter, Times(clock)))
        return "ui/tasks"
    }
}
