package com.ade.api.ui

import com.ade.api.ErrorCode
import com.ade.application.GetInbox
import com.ade.domain.GitHubSite
import com.ade.domain.Inbox
import com.ade.domain.Viewer
import java.time.Clock
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam

// 사람이 할 일의 화면. 작업과 질문의 버튼은 그 controller로 보내고 여기로 돌아온다. 막힌 프로젝트를 확인하면 이어서 다시 시작하게 그 프로젝트의 화면으로 간다.
@Controller
class InboxPageController(
    private val getInbox: GetInbox,
    private val layoutInfo: LayoutInfo,
    private val gitHubSite: GitHubSite,
    private val clock: Clock,
) {
    // error는 바로 앞에 누른 버튼이 거절된 이유(ErrorCode)다. 아는 코드만 보여 준다.
    @GetMapping(InboxPage.PATH)
    fun show(@RequestParam(required = false) error: String?, viewer: Viewer?, model: Model): String {
        val inbox: Inbox = getInbox.execute(viewer)
        LayoutInfo.countInbox(inbox.counts.total)
        model.addAttribute("page", InboxPage.of(inbox, layoutInfo.marks, gitHubSite, Times(clock)))
        model.addAttribute("error", ErrorCode.entries.find { it.code == error }?.detail)
        return "ui/inbox"
    }
}
