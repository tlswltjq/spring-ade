package com.ade.api.ui

import com.ade.application.GetConflict
import com.ade.domain.GitHubSite
import com.ade.domain.TaskId
import com.ade.domain.Viewer
import java.time.Clock
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam

// 작업의 PR이 기준 branch와 무엇이 충돌했는지 비교한 화면. 읽기만 한다. 고른 것은 사람이 GitHub에서 한다.
@Controller
class ConflictPageController(
    private val getConflict: GetConflict,
    private val layoutInfo: LayoutInfo,
    private val gitHubSite: GitHubSite,
    private val clock: Clock,
) {
    // back은 돌아갈 목록이다. 작업 상세와 같이 처음 열 때 어디서 왔는지 보고 주소에 적는다(TaskPageController).
    @GetMapping("/ui/tasks/{id}/conflict")
    fun show(
        @PathVariable id: String,
        @RequestParam(required = false) back: String?,
        @RequestHeader(HttpHeaders.REFERER, required = false) referer: String?,
        @RequestHeader(HttpHeaders.HOST, required = false) host: String?,
        viewer: Viewer?,
        model: Model,
    ): String {
        if (back == null) ReturnLink.before(referer, host, id)?.let { return "redirect:${it.addTo("/ui/tasks/$id/conflict")}" }
        model.addAttribute("conflict", ConflictPage.of(getConflict.execute(TaskId(id), viewer), gitHubSite, Times(clock), ReturnLink.of(back), layoutInfo.hasLogin))
        return "ui/conflict"
    }
}
