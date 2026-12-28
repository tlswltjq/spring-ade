package com.ade.api.ui

import com.ade.api.ErrorCode
import com.ade.application.GetAgentReaches
import com.ade.application.GetAgentVersions
import com.ade.application.GetAgents
import com.ade.application.GetDefaultAgents
import com.ade.application.GetResources
import com.ade.application.RegisterAgent
import com.ade.domain.AgentExecutor
import com.ade.domain.AgentProfile
import com.ade.domain.AgentReach
import com.ade.domain.AgentResources
import com.ade.domain.AnalysisToolNames
import com.ade.domain.RegisteredAgent
import com.ade.domain.Viewer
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
    private val getAgentReaches: GetAgentReaches,
    private val getDefaultAgents: GetDefaultAgents,
    private val getResources: GetResources,
    private val registerAgent: RegisterAgent,
    private val clock: Clock,
) {
    @GetMapping("/ui/agents")
    fun list(viewer: Viewer?, model: Model): String {
        model.addAttribute("page", AgentListPage.of(getAgents.execute(), getAgentReaches.execute(viewer), getDefaultAgents.execute(), getResources.execute(), Times(clock)))
        return "ui/agents"
    }

    @GetMapping("/ui/agents/new")
    fun showNew(viewer: Viewer?, model: Model): String = showForm(viewer, form = null, versions = null, model)

    // 이름이 new인 에이전트는 위의 주소와 겹쳐 고치는 화면만 있다(AgentLink).
    @GetMapping("/ui/agents/{name}")
    fun show(viewer: Viewer?, @PathVariable name: String, model: Model): String {
        val versions: List<RegisteredAgent> = getAgentVersions.execute(name)
        model.addAttribute("page", AgentDetailPage.of(versions, reachOf(viewer, name), getDefaultAgents.execute(), registeredResources(), Times(clock)))
        return "ui/agent"
    }

    // 지금의 값을 채워 둔다. 도구가 아닌 칸을 비우면 API와 같이 앞의 값이 아니라 기본값이 된다.
    @GetMapping("/ui/agents/{name}/edit")
    fun showEdit(viewer: Viewer?, @PathVariable name: String, model: Model): String = showForm(viewer, form = null, getAgentVersions.execute(name), model)

    @PostMapping("/ui/agents/new")
    fun register(viewer: Viewer?, form: AgentForm, response: HttpServletResponse, model: Model): String {
        // API는 있는 이름이면 고친다. 여기서는 새로 만들려다가 다른 에이전트를 고치지 않게 한다.
        if (getAgents.execute().any { it.profile.name == form.name.trim() }) {
            return reject(viewer, form, null, "이미 있는 이름입니다. 고치려면 그 에이전트의 화면에서 고칩니다.", ErrorCode.INVALID_AGENT_REQUEST, response, model)
        }
        return save(viewer, form, null, "/ui/agents", response, model)
    }

    @PostMapping("/ui/agents/{name}/edit")
    fun edit(viewer: Viewer?, @PathVariable name: String, form: AgentForm, response: HttpServletResponse, model: Model): String =
        save(viewer, form.withName(name), getAgentVersions.execute(name), AgentLink(name).href, response, model)

    // 저장하지 않는다. 적은 값은 그대로 두고 도구만 실행기의 기본값으로 채워, 지금 버전과 무엇이 다른지 보여 준다.
    @PostMapping("/ui/agents/{name}/edit", params = ["defaults"])
    fun fillTools(viewer: Viewer?, @PathVariable name: String, form: AgentForm, model: Model): String {
        val versions: List<RegisteredAgent> = getAgentVersions.execute(name)
        return showForm(viewer, form.withName(name).withTools(versions.first().profile.executor.defaultTools), versions, model)
    }

    // versions는 고치는 에이전트의 모든 버전이다. 새로 등록하면 없다.
    private fun save(viewer: Viewer?, form: AgentForm, versions: List<RegisteredAgent>?, done: String, response: HttpServletResponse, model: Model): String {
        try {
            val current: RegisteredAgent? = versions?.first()
            val profile: AgentProfile = form.toRequest(current?.profile).toProfile(form.name.trim())
            // 버전을 모르면 고치지 않는다. 다른 화면에서 줄인 도구를 옛 값으로 되돌릴 수 있다.
            registerAgent.execute(profile, expectedVersion = current?.let { form.version.toIntOrNull() ?: 0 })
        } catch (e: RuntimeException) {
            val errorCode: ErrorCode = ErrorCode.of(e) ?: throw e
            if (errorCode != ErrorCode.AGENT_CHANGED) return reject(viewer, form, versions, explain(errorCode, e), errorCode, response, model)
            // 무엇이 달라지는지 보여 주었으므로 다시 저장하면 받는다.
            val latest: List<RegisteredAgent> = getAgentVersions.execute(form.name)
            return reject(viewer, form.withVersion(latest.first().version), latest, explain(errorCode, e), errorCode, response, model)
        }
        return "redirect:$done"
    }

    // API의 설명에는 요청 본문의 이름이 있어 화면의 칸과 맞지 않는다. 그런 것만 화면의 말로 바꾼다.
    private fun explain(errorCode: ErrorCode, e: RuntimeException): String = when (errorCode) {
        ErrorCode.INVALID_AGENT_REQUEST -> e.message ?: errorCode.detail
        ErrorCode.AGENT_CHANGED -> "화면을 연 뒤에 새 버전이 생겨 저장하지 않았습니다. 적은 값은 그대로 두었습니다. 지금 버전에서 무엇이 바뀌는지 아래에서 보고 다시 저장합니다."
        ErrorCode.RESOURCE_BUDGET_TOO_SMALL -> "자원의 예산이 한 번 실행할 때 예약하는 금액(비용 상한의 1.2배)보다 작습니다."
        ErrorCode.TOOL_NOT_SUPPORTED ->
            "실행기가 쓸 수 없는 도구가 있습니다. 이슈 분석에는 ${AnalysisToolNames.ALL.joinToString()}만, Codex에는 Read, Edit, Write, Bash와 Bash(명령 *)만 적을 수 있습니다."
        ErrorCode.FALLBACK_NOT_SUITABLE -> "대체 에이전트로는 코드를 고치는 다른 에이전트만 고를 수 있습니다. 따라가면 자기에게 돌아오는 연결은 안 됩니다. 이슈 분석에는 고를 수 없습니다."
        else -> errorCode.detail
    }

    // 적은 값을 그대로 두고 이유를 보여 준다.
    private fun reject(viewer: Viewer?, form: AgentForm, versions: List<RegisteredAgent>?, reason: String, errorCode: ErrorCode, response: HttpServletResponse, model: Model): String {
        response.status = errorCode.status.value()
        model.addAttribute("error", reason)
        return showForm(viewer, form, versions, model)
    }

    // form이 없으면 지금의 값을 채운다.
    private fun showForm(viewer: Viewer?, form: AgentForm?, versions: List<RegisteredAgent>?, model: Model): String {
        val usable: Set<AgentExecutor> = AgentFormPage.usable(registeredResources())
        val current: RegisteredAgent? = versions?.first()
        val shown: AgentForm = form ?: current?.let { AgentForm.of(it.profile).withVersion(it.version) } ?: AgentForm.empty(usable)
        val editing: CurrentAgent? = current?.let { CurrentAgent(it.profile.name, it.version, AgentReachInfo.of(reachOf(viewer, it.profile.name)), shown.toolChange(it.profile), shown.losesTasks(it.profile), otherChanges(shown, it.profile)) }
        model.addAttribute("page", AgentFormPage.of(shown, editing, getAgents.execute(), registeredResources(), unsent = form != null))
        return "ui/agent-form"
    }

    private fun otherChanges(form: AgentForm, current: AgentProfile): List<AgentChange>? = try {
        AgentChange.between(current, form.toRequest(current).toProfile(current.name).copy(allowedTools = current.allowedTools))
    } catch (e: RuntimeException) {
        if (ErrorCode.of(e) == null) throw e
        null
    }

    private fun registeredResources() = AgentResources(getResources.execute().map { it.resource })

    private fun reachOf(viewer: Viewer?, name: String): AgentReach = getAgentReaches.execute(viewer).getValue(name)
}
