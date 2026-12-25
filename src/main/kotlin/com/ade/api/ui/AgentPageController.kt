package com.ade.api.ui

import com.ade.api.ErrorCode
import com.ade.application.GetAgentVersions
import com.ade.application.GetAgents
import com.ade.application.GetDefaultAgentName
import com.ade.application.GetResources
import com.ade.application.RegisterAgent
import jakarta.servlet.http.HttpServletResponse
import java.time.Clock
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping

// 에이전트와 자원의 화면, 에이전트를 등록하고 고치는 화면.
@Controller
class AgentPageController(
    private val getAgents: GetAgents,
    private val getAgentVersions: GetAgentVersions,
    private val getDefaultAgentName: GetDefaultAgentName,
    private val getResources: GetResources,
    private val registerAgent: RegisterAgent,
    private val clock: Clock,
) {
    @GetMapping("/ui/agents")
    fun list(model: Model): String {
        model.addAttribute("page", AgentListPage.of(getAgents.execute(), getDefaultAgentName.execute(), getResources.execute(), Times(clock)))
        return "ui/agents"
    }

    @GetMapping("/ui/agents/new")
    fun showNew(model: Model): String = showForm(AgentForm.empty(), null, model)

    // 지금의 값을 채워 둔다. API와 같이, 비우면 앞의 값이 아니라 기본값이 된다.
    @GetMapping("/ui/agents/{name}/edit")
    fun showEdit(@PathVariable name: String, model: Model): String = showForm(AgentForm.of(getAgentVersions.execute(name).first().profile), name, model)

    @PostMapping("/ui/agents/new")
    fun register(form: AgentForm, response: HttpServletResponse, model: Model): String {
        // API는 있는 이름이면 고친다. 여기서는 새로 만들려다가 다른 에이전트를 고치지 않게 한다.
        if (getAgents.execute().any { it.profile.name == form.name.trim() }) {
            return reject(form, null, "이미 있는 이름입니다. 고치려면 그 에이전트의 \"고치기\"를 누릅니다.", ErrorCode.INVALID_AGENT_REQUEST, response, model)
        }
        return save(form, null, response, model)
    }

    @PostMapping("/ui/agents/{name}/edit")
    fun edit(@PathVariable name: String, form: AgentForm, response: HttpServletResponse, model: Model): String {
        getAgentVersions.execute(name)
        return save(form.withName(name), name, response, model)
    }

    private fun save(form: AgentForm, editing: String?, response: HttpServletResponse, model: Model): String {
        try {
            registerAgent.execute(form.toRequest().toProfile(form.name.trim()))
        } catch (e: RuntimeException) {
            val errorCode: ErrorCode = ErrorCode.of(e) ?: throw e
            // API의 설명은 본문의 이름으로 적혀 있어 화면의 칸과 맞지 않는다.
            val reason: String = if (errorCode == ErrorCode.INVALID_AGENT_REQUEST) "올바르지 않은 값이 있습니다. 칸마다 아래의 설명을 확인해 주세요." else errorCode.detail
            return reject(form, editing, reason, errorCode, response, model)
        }
        return "redirect:/ui/agents"
    }

    // 적은 값을 그대로 두고 이유를 보여 준다.
    private fun reject(form: AgentForm, editing: String?, reason: String, errorCode: ErrorCode, response: HttpServletResponse, model: Model): String {
        response.status = errorCode.status.value()
        model.addAttribute("error", reason)
        return showForm(form, editing, model)
    }

    private fun showForm(form: AgentForm, editing: String?, model: Model): String {
        model.addAttribute("page", AgentFormPage.of(form, editing, getAgents.execute(), getResources.execute()))
        return "ui/agent-form"
    }
}
