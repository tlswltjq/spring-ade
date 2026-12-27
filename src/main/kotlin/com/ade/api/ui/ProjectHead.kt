package com.ade.api.ui

import com.ade.api.ErrorCode
import com.ade.domain.AgentWork
import com.ade.domain.DefaultAgentProblem
import com.ade.domain.GitHubRepository
import com.ade.domain.GitHubSite
import com.ade.domain.LoginExpiredException
import com.ade.domain.Project
import com.ade.domain.ProjectId
import com.ade.domain.ProjectNotFoundException
import com.ade.domain.ProjectState
import com.ade.domain.SettingsRejectedException
import com.ade.domain.TaskOrder
import com.ade.domain.WorkObstacle
import com.ade.domain.WorkReadiness

// 프로젝트의 모든 화면 위에 함께 보여 줄 것.
class ProjectHead(
    val id: String,
    val name: String,
    val gitHubHref: String,
    // Public이나 Private.
    val visibility: String,
    val badge: Badge,
    val version: Int,
    val tabs: List<ProjectTab>,
) {
    companion object {
        fun of(project: Project, selected: ProjectSection, site: GitHubSite) = with(project) {
            ProjectHead(
                id.value, repository.name, site.repository(repository.name), repository.visibility, state.badge, version,
                ProjectSection.entries.map { ProjectTab(it.name.lowercase(), it.label, "/ui/projects/${id.value}${it.path}", it == selected) },
            )
        }
    }
}

class ProjectTab(
    val id: String,
    val label: String,
    val href: String,
    val selected: Boolean,
)

enum class ProjectSection(val label: String, val path: String) {
    OVERVIEW("Overview", ""),
    ISSUES("Issues", "/issues"),
    TASKS("Tasks", "/tasks"),
    PULL_REQUESTS("Pull requests", "/pulls"),
    AUTO_MERGE("Auto-merge", "/auto-merge"),
    SETTINGS("Settings", "/settings"),
}

val GitHubRepository.visibility: String get() = if (isPrivate) "Private" else "Public"

val ProjectState.badge: Badge
    get() = when (this) {
        ProjectState.DRAFT -> Badge("Setup", "warning")
        ProjectState.VERIFYING -> Badge("Verifying", "running")
        ProjectState.READY -> Badge("Active", "good")
        ProjectState.PAUSED -> Badge("Paused", "plain")
        ProjectState.BLOCKED -> Badge("Blocked", "critical")
        ProjectState.ARCHIVED -> Badge("Archived", "plain")
    }

// 맡기는 버튼을 누를 수 없는 이유.
fun messageOf(obstacle: WorkObstacle, state: ProjectState, work: String): String = when (obstacle) {
    WorkObstacle.PROJECT_NOT_READY -> when (state) {
        ProjectState.PAUSED -> "프로젝트를 멈춰 두어 맡길 수 없습니다. Overview에서 Resume을 누릅니다."
        ProjectState.BLOCKED -> "저장소를 볼 권한이 없어 맡길 수 없습니다. Overview에서 이유를 봅니다."
        ProjectState.ARCHIVED -> "보관한 프로젝트라 맡길 수 없습니다."
        else -> "아직 Active가 아니라 맡길 수 없습니다. Settings에서 시작합니다."
    }
    WorkObstacle.NO_AGENT -> "${work}을 맡을 수 있는 에이전트가 없습니다."
    WorkObstacle.NO_RESOURCE -> "${work}을 맡을 에이전트가 쓸 자원이 없습니다. 서버의 설정(ade.resources)에 적고 서버를 다시 켭니다."
}

// 그 이유를 풀러 갈 곳. projectId는 프로젝트가 멈춘 것일 때만 쓴다. 없으면 프로젝트의 목록이다.
fun linkOf(obstacle: WorkObstacle, state: ProjectState, projectId: ProjectId?): StepLink = when (obstacle) {
    WorkObstacle.PROJECT_NOT_READY -> when {
        projectId == null -> StepLink("Projects", "/ui/projects")
        state == ProjectState.DRAFT || state == ProjectState.VERIFYING -> StepLink("Settings", "/ui/projects/${projectId.value}/settings")
        else -> StepLink("Overview", "/ui/projects/${projectId.value}")
    }
    WorkObstacle.NO_AGENT -> StepLink("New agent", "/ui/agents/new")
    WorkObstacle.NO_RESOURCE -> StepLink("Agents", "/ui/agents")
}

// 화면에서는 에이전트를 골라 맡길 수 있어도, 이슈의 댓글로 시킨 일은 할 수 없는 이유. 할 수 있으면 null이다.
fun defaultProblemOf(readiness: WorkReadiness): String? {
    val command: String = when (readiness.work) {
        AgentWork.TASK -> "/ade"
        AgentWork.ANALYSIS -> "/ade 분석"
    }
    val result: String = if (readiness.defaultProblem == DefaultAgentProblem.NO_RESOURCE) "댓글로 시킨 것은 실행할 수 없습니다." else "댓글은 맡을 수 없습니다."
    return defaultCauseOf(readiness)?.let { "$it 이슈의 $command $result" }
}

// 고르지 않으면 맡길 수 없는 까닭. 뒤에 할 수 없는 일을 이어 적는다.
fun defaultCauseOf(readiness: WorkReadiness): String? {
    val agent: String = when (readiness.work) {
        AgentWork.TASK -> "기본 에이전트"
        AgentWork.ANALYSIS -> "기본 분석 에이전트"
    }
    return when (readiness.defaultProblem) {
        DefaultAgentProblem.NOT_CHOSEN -> "${agent}를 정하지 않아"
        DefaultAgentProblem.NOT_REGISTERED -> "$agent(${readiness.configured})를 등록하지 않아"
        DefaultAgentProblem.READ_ONLY -> "$agent(${readiness.configured})에 코드를 고칠 도구가 없어"
        DefaultAgentProblem.NO_RESOURCE -> "$agent(${readiness.configured})가 쓸 자원이 없어"
        null -> null
    }
}

// 프로젝트의 화면에서 거절된 이유. API의 설명에는 요청 본문의 이름이 있어 화면의 칸과 맞지 않는 것이 있다. 그런 것만 화면의 말로 바꾼다.
object ProjectRejection {
    // 프로젝트가 없거나 다시 로그인해야 하면 돌아갈 화면이 없으므로 그대로 던진다.
    fun codeOf(e: RuntimeException): ErrorCode {
        if (e is ProjectNotFoundException || e is LoginExpiredException) throw e
        return ErrorCode.of(e) ?: throw e
    }

    fun messageOf(e: RuntimeException): String = codeOf(e).let { if (e is SettingsRejectedException) e.reason else messageOf(it) }

    // 주소에 적힌 코드. 아는 코드만 보여 준다.
    fun find(code: String?): String? = ErrorCode.entries.find { it.code == code }?.let { messageOf(it) }

    private fun messageOf(errorCode: ErrorCode): String = when (errorCode) {
        ErrorCode.INVALID_GOAL -> "무엇을 만들지 ${TaskOrder.MAX_INSTRUCTION_LENGTH}자까지 적습니다."
        ErrorCode.INVALID_PROJECT_WORK -> "Scope는 영문 소문자, 숫자, -로 50자까지, Instructions는 4000자까지 적습니다."
        ErrorCode.SUBMISSION_KEY_REQUIRED -> "보낸 내용이 온전하지 않습니다. 다시 맡깁니다."
        ErrorCode.SUBMISSION_KEY_REUSED -> "이 화면에서 이미 다른 내용으로 맡겼습니다. 아래의 Tasks & analyses를 보고, 새로 맡기려면 버튼을 한 번 더 누릅니다."
        ErrorCode.DIFFERENT_INSTRUCTION -> "Scope가 같은 작업이 다른 지시로 진행 중입니다. 끝난 뒤 맡기거나 Scope를 다르게 적습니다."
        ErrorCode.DIFFERENT_AGENT -> "Scope가 같은 작업을 다른 에이전트가 맡고 있습니다. 끝난 뒤 맡기거나 Scope를 다르게 적습니다."
        ErrorCode.DIFFERENT_PRIOR_TASK -> "Scope가 같은 작업이 다른 순서로 진행 중입니다. 끝난 뒤 맡기거나 Scope를 다르게 적습니다."
        ErrorCode.WORK_OVERLAP -> "이 이슈에 이미 맡긴 일이 있어 접수하지 않았습니다. 아래에서 보고, 따로 맡기려면 버튼을 한 번 더 누릅니다."
        ErrorCode.PRIOR_TASK_REJECTED -> "고른 작업 뒤에는 이을 수 없습니다. 이슈와 Scope가 같거나, 기준 branch가 다릅니다. 같은 이슈의 작업을 이으려면 Scope를 나눕니다."
        ErrorCode.AGENT_NOT_REGISTERED -> "맡을 에이전트를 고릅니다."
        ErrorCode.AGENT_NOT_SUITABLE -> "이 일을 맡을 수 없는 에이전트입니다. 코드를 고칠 도구가 없거나 하는 일이 다릅니다. 다른 에이전트를 고릅니다."
        else -> errorCode.detail
    }
}
