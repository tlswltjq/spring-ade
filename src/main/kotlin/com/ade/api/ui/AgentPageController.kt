package com.ade.api.ui

import com.ade.api.ErrorCode
import com.ade.application.GetAgentVersions
import com.ade.application.GetAgents
import com.ade.application.GetDefaultAgents
import com.ade.application.GetResources
import com.ade.application.RegisterAgent
import com.ade.domain.AgentProfile
import com.ade.domain.AnalysisToolNames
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
    private val getDefaultAgents: GetDefaultAgents,
    private val getResources: GetResources,
    private val registerAgent: RegisterAgent,
    private val clock: Clock,
) {
    @GetMapping("/ui/agents")
    fun list(model: Model): String {
        model.addAttribute("page", AgentListPage.of(getAgents.execute(), getDefaultAgents.execute(), getResources.execute(), Times(clock)))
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
        return save(form, null, null, response, model)
    }

    @PostMapping("/ui/agents/{name}/edit")
    fun edit(@PathVariable name: String, form: AgentForm, response: HttpServletResponse, model: Model): String {
        val current: AgentProfile = getAgentVersions.execute(name).first().profile
        return save(form.withName(name), name, current, response, model)
    }

    private fun save(form: AgentForm, editing: String?, current: AgentProfile?, response: HttpServletResponse, model: Model): String {
        try {
            registerAgent.execute(form.toRequest(current).toProfile(form.name.trim()))
        } catch (e: RuntimeException) {
            val errorCode: ErrorCode = ErrorCode.of(e) ?: throw e
            return reject(form, editing, explain(errorCode, e), errorCode, response, model)
        }
        return "redirect:/ui/agents"
    }

    // API의 설명에는 요청 본문의 이름이 있어 화면의 칸과 맞지 않는다. 그런 것만 화면의 말로 바꾼다.
    private fun explain(errorCode: ErrorCode, e: RuntimeException): String = when (errorCode) {
        ErrorCode.INVALID_AGENT_REQUEST -> e.message ?: errorCode.detail
        ErrorCode.RESOURCE_BUDGET_TOO_SMALL -> "자원의 예산이 한 번 실행할 때 잡아 두는 금액(금액 상한의 1.2배)보다 작습니다."
        ErrorCode.TOOL_NOT_SUPPORTED ->
            "실행기가 쓸 수 없는 도구가 있습니다. 이슈 분석에는 ${AnalysisToolNames.ALL.joinToString()}만, Codex에는 Read, Edit, Write, Bash와 Bash(명령 *)만 적을 수 있습니다."
        ErrorCode.FALLBACK_NOT_SUITABLE -> "이어 맡을 에이전트로는 코드를 고치는 다른 에이전트만 고를 수 있습니다. 따라가면 자기에게 돌아오는 연결은 안 됩니다. 이슈 분석에는 고를 수 없습니다."
        else -> errorCode.detail
    }

    // 적은 값을 그대로 두고 이유를 보여 준다.
    private fun reject(form: AgentForm, editing: String?, reason: String, errorCode: ErrorCode, response: HttpServletResponse, model: Model): String {
        response.status = errorCode.status.value()
        model.addAttribute("error", reason)
        return showForm(form, editing, model)
    }

    private fun showForm(form: AgentForm, editing: String?, model: Model): String {
        model.addAttribute("page", AgentFormPage.of(form, editing, getAgents.execute(), getResources.execute(), rejected = model.containsAttribute("error")))
        return "ui/agent-form"
    }
}
