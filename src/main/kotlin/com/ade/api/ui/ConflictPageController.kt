package com.ade.api.ui

import com.ade.application.GetConflict
import com.ade.domain.GitHubSite
import com.ade.domain.TaskId
import com.ade.domain.Viewer
import java.time.Clock
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable

// 작업의 PR이 기준 branch와 무엇이 부딪혔는지 견준 화면. 읽기만 한다. 고른 것은 사람이 GitHub에서 한다.
@Controller
class ConflictPageController(
    private val getConflict: GetConflict,
    private val gitHubSite: GitHubSite,
    private val clock: Clock,
) {
    @GetMapping("/ui/tasks/{id}/conflict")
    fun show(@PathVariable id: String, viewer: Viewer?, model: Model): String {
        model.addAttribute("conflict", ConflictPage.of(getConflict.execute(TaskId(id), viewer), gitHubSite, Times(clock)))
        return "ui/conflict"
    }
}
