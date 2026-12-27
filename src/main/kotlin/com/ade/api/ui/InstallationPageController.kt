package com.ade.api.ui

import com.ade.ConditionalOnAppMode
import com.ade.api.InstallationStates
import com.ade.application.ConnectInstallation
import com.ade.domain.InstallationNotConfirmedException
import com.ade.domain.InstallationPage
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import jakarta.servlet.http.HttpServletRequest
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam

// GitHub App을 설치하러 보내고, 돌아오면 그 설치를 연결한다. callback은 App의 Setup URL이다. 로그인의 callback과는 다르다.
// https://docs.github.com/en/apps/creating-github-apps/registering-a-github-app/about-the-setup-url
@Controller
@ConditionalOnAppMode
class InstallationPageController(
    private val connectInstallation: ConnectInstallation,
    private val installationPage: InstallationPage,
    private val installationStates: InstallationStates,
) {
    @GetMapping("/ui/installations/new")
    fun start(viewer: Viewer, request: HttpServletRequest): String = "redirect:${installationPage.url(installationStates.issue(request, viewer.workspaceId))}"

    @GetMapping("/ui/installations/callback")
    fun finish(
        viewer: Viewer,
        token: UserToken,
        // GitHub가 붙이지만 주소를 아는 사람은 누구나 바꿔 보낼 수 있다.
        @RequestParam("installation_id", required = false) installationId: Long?,
        @RequestParam("setup_action", required = false) action: String?,
        @RequestParam(required = false) state: String?,
        request: HttpServletRequest,
        model: Model,
    ): String {
        val isStartedHere: Boolean = installationStates.consume(request, viewer.workspaceId, state)
        // 조직의 주인이 아니면 설치를 부탁하는 데서 끝난다. 아직 설치가 없으므로 연결할 것도 없다.
        if (action == "request") return show(model, "승인을 기다립니다", "조직의 관리자에게 설치를 부탁했습니다. 관리자가 승인한 뒤에 GitHub 연결을 다시 하면 됩니다.")
        if (!isStartedHere) throw InstallationNotConfirmedException()
        if (installationId == null) return show(model, "설치하지 않았습니다", "GitHub에서 App의 설치를 마치지 않았습니다. 연결한 것은 없습니다.")
        connectInstallation.execute(viewer, token, installationId)
        return "redirect:/ui/projects/import?installation=$installationId"
    }

    private fun show(model: Model, title: String, text: String): String {
        model.addAttribute("title", title)
        model.addAttribute("text", text)
        return "ui/installation"
    }
}
