package com.ade.domain

import java.time.Instant

// 저장소의 등록과 로그인을 어디에 두는지. 설정 ade.mode다.
enum class AdeMode {
    // 설정 파일에 적은 저장소와 token 하나를 쓴다. 로그인이 없고 이 컴퓨터에서만 접속한다.
    LOCAL,

    // DB의 프로젝트와 GitHub App을 쓴다. 허용한 사람만 로그인한다.
    APP,
}

// 프로젝트. 사람이 등록한 GitHub 저장소 하나다.
class Project(
    val id: ProjectId,
    val workspaceId: WorkspaceId,
    val repository: GitHubRepository,
    val state: ProjectState,
    // 새 일이 따를 설정. 활성화하기 전이면 없다.
    val activeRevisionId: RevisionId?,
    // 이때부터 쓴 댓글에만 움직인다. GitHub의 시각이다.
    val watchFrom: Instant?,
    // 상태나 설정이 바뀔 때마다 는다.
    val version: Int,
    // BLOCKED일 때의 이유.
    val blockedReason: String?,
    val createdAt: Instant,
) {
    val ref: RepositoryRef = RepositoryRef(repository.name, id)
}

@JvmInline
value class WorkspaceId(val value: String)

// DRAFT -> VERIFYING -> DRAFT -> READY <-> PAUSED. 첫 활성화 뒤의 검증은 상태를 바꾸지 않는다.
// 보관한 것 말고는 언제든 BLOCKED가 될 수 있다. 권한을 되찾으면 활성화한 적이 있을 때 PAUSED, 아니면 DRAFT다. 저절로 READY가 되지 않는다.
enum class ProjectState {
    // 등록했고 아직 일을 맡지 않는다.
    DRAFT,
    // 첫 설정이 도는지 확인하고 있다.
    VERIFYING,
    // 일을 맡는다.
    READY,
    // 사람이 멈췄다. 실행 중인 작업은 끝까지 하고, 기다리는 작업은 시작하지 않는다.
    PAUSED,
    // App의 설치나 저장소를 볼 권한을 잃었다. 실행 중인 작업도 멈춘다.
    BLOCKED,
    // 보관했다. 기록만 본다.
    ARCHIVED,
    ;

    fun canMoveTo(next: ProjectState): Boolean = when (this) {
        DRAFT -> next == VERIFYING || next == READY || next == BLOCKED || next == ARCHIVED
        VERIFYING -> next == DRAFT || next == BLOCKED
        READY -> next == READY || next == PAUSED || next == BLOCKED || next == ARCHIVED
        PAUSED -> next == READY || next == BLOCKED || next == ARCHIVED
        BLOCKED -> next == PAUSED || next == DRAFT || next == BLOCKED || next == ARCHIVED
        ARCHIVED -> next == DRAFT
    }
}

// 사람이 정하는 설정. 저장하면 ProjectRevision이 된다.
class ProjectSettings(
    // 작업 branch를 따고 PR을 보낼 기준 branch.
    val baseBranch: String,
    // 작업을 맡을 에이전트. 없으면 서버의 기본 에이전트다.
    val agent: String?,
    // 분석을 맡을 에이전트. 없으면 서버의 기본 분석 에이전트다.
    val analyst: String?,
    // 서버의 설정(ade.setup-profiles)에 있는 준비 방법의 이름. 없으면 기본 image만 쓴다. 저장소가 주는 명령을 준비에 쓰지 않는다.
    val setupProfile: String?,
    // agent가 끝나면 서버가 실행하는 검증.
    val checks: List<Check>,
) {
    init {
        require(baseBranch.isNotBlank()) { "기준 branch가 비어 있습니다." }
    }

    companion object {
        private const val MAX_BRANCH_LENGTH = 200

        // git check-ref-format의 규칙 가운데 필요한 것. 마디는 "."이나 "-"로 시작하지 않고 ".lock"이나 "."으로 끝나지 않는다.
        private val BRANCH = Regex("""(?!.*(\.\.|@\{|\.lock(/|$)|\.(/|$)))[^\s\p{Cntrl}~^:?*\[\\/.-][^\s\p{Cntrl}~^:?*\[\\/]*(/[^\s\p{Cntrl}~^:?*\[\\/.-][^\s\p{Cntrl}~^:?*\[\\/]*)*""")

        // git이 다르게 읽는 글자를 막는다. 예를 들어 "*"면 모든 branch를 받는다.
        fun isBranchName(name: String): Boolean = name.length <= MAX_BRANCH_LENGTH && BRANCH.matches(name)
    }
}

// 저장한 설정. 바뀌지 않는다.
class ProjectRevision(
    val id: RevisionId,
    val projectId: ProjectId,
    // 프로젝트마다 1부터 센다.
    val number: Int,
    val settings: ProjectSettings,
    // 저장할 때 setupProfile이 가리킨 환경. 서버의 설정이 바뀌어도 그대로다.
    val runtime: AgentRuntime,
    val createdBy: UserId?,
    val createdAt: Instant,
)

@JvmInline
value class RevisionId(val value: String)

// 이 프로젝트가 없거나, 보는 사람의 것이 아니다. 둘을 구분해 주지 않는다.
class ProjectNotFoundException : RuntimeException()

// 화면을 연 뒤에 프로젝트가 바뀌었다.
class ProjectChangedException : RuntimeException()

// 지금 상태에서는 할 수 없다.
class ProjectStateException(val state: ProjectState) : RuntimeException("지금 상태에서는 할 수 없습니다: $state")

// 진행 중인 작업이나 분석, 끝나지 않은 Goal이 있어 보관할 수 없다.
class ProjectBusyException : RuntimeException()

// 확인에 성공한 마지막 설정이 아니라 활성화할 수 없다.
class RevisionNotVerifiedException : RuntimeException()
