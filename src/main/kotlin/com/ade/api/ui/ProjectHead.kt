package com.ade.api.ui

import com.ade.api.ErrorCode
import com.ade.domain.GitHubRepository
import com.ade.domain.GitHubSite
import com.ade.domain.LoginExpiredException
import com.ade.domain.Project
import com.ade.domain.ProjectNotFoundException
import com.ade.domain.ProjectState
import com.ade.domain.SettingsRejectedException
import com.ade.domain.TaskOrder
import com.ade.domain.WorkObstacle

// 프로젝트의 모든 화면 위에 함께 보여 줄 것.
class ProjectHead(
    val id: String,
    val name: String,
    val gitHubHref: String,
    // 공개나 비공개.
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
    OVERVIEW("개요", ""),
    ISSUES("이슈", "/issues"),
    TASKS("작업", "/tasks"),
    PULL_REQUESTS("PR", "/pulls"),
    AUTO_MERGE("자동 병합", "/auto-merge"),
    SETTINGS("설정", "/settings"),
}

val GitHubRepository.visibility: String get() = if (isPrivate) "비공개" else "공개"

val ProjectState.badge: Badge
    get() = when (this) {
        ProjectState.DRAFT -> Badge("설정 중", "warning")
        ProjectState.VERIFYING -> Badge("확인 중", "running")
        ProjectState.READY -> Badge("사용 중", "good")
        ProjectState.PAUSED -> Badge("일시 중지", "plain")
        ProjectState.BLOCKED -> Badge("접근 불가", "critical")
        ProjectState.ARCHIVED -> Badge("보관됨", "plain")
    }

// 맡기는 버튼을 누를 수 없는 이유.
fun messageOf(obstacle: WorkObstacle, state: ProjectState, work: String): String = when (obstacle) {
    WorkObstacle.PROJECT_NOT_READY -> when (state) {
        ProjectState.PAUSED -> "프로젝트를 멈춰 두어 맡길 수 없습니다. 개요에서 '다시 시작'을 누릅니다."
        ProjectState.BLOCKED -> "저장소를 볼 권한이 없어 맡길 수 없습니다. 개요에서 이유를 봅니다."
        ProjectState.ARCHIVED -> "보관한 프로젝트라 맡길 수 없습니다."
        else -> "아직 설정을 마치지 않아 맡길 수 없습니다. 설정에서 시작합니다."
    }
    WorkObstacle.NO_AGENT -> "${work}을 맡을 에이전트를 아직 등록하지 않았습니다."
    WorkObstacle.NO_RESOURCE -> "${work}을 맡을 에이전트가 쓸 자원이 없습니다. 서버의 설정(ade.resources)에 적고 서버를 다시 켭니다."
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
        ErrorCode.INVALID_PROJECT_WORK -> "범위는 영문 소문자, 숫자, -로 50자까지, 지시는 4000자까지 적습니다."
        ErrorCode.SUBMISSION_KEY_REQUIRED -> "보낸 내용이 온전하지 않습니다. 다시 맡깁니다."
        ErrorCode.SUBMISSION_KEY_REUSED -> "이 화면에서 이미 다른 내용으로 맡겼습니다. 아래의 작업과 분석을 보고, 새로 맡기려면 버튼을 한 번 더 누릅니다."
        ErrorCode.DIFFERENT_INSTRUCTION -> "범위가 같은 작업이 다른 지시로 진행 중입니다. 끝난 뒤 맡기거나 범위를 다르게 적습니다."
        ErrorCode.DIFFERENT_AGENT -> "범위가 같은 작업을 다른 에이전트가 맡고 있습니다. 끝난 뒤 맡기거나 범위를 다르게 적습니다."
        ErrorCode.DIFFERENT_PRIOR_TASK -> "범위가 같은 작업이 다른 순서로 진행 중입니다. 끝난 뒤 맡기거나 범위를 다르게 적습니다."
        ErrorCode.PRIOR_TASK_REJECTED -> "고른 작업 뒤에는 이을 수 없습니다. 이슈와 범위가 같거나, 기준 브랜치가 다릅니다. 같은 이슈의 작업을 이으려면 범위를 나눕니다."
        ErrorCode.AGENT_NOT_REGISTERED, ErrorCode.AGENT_NOT_SUITABLE -> "맡을 에이전트를 고릅니다."
        else -> errorCode.detail
    }
}
