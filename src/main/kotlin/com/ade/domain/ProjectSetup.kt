package com.ade.domain

// 등록할 수 있는 저장소의 목록 한 쪽.
class RepositoryCandidates(
    val items: List<RepositoryCandidate>,
    // 1부터 센다.
    val page: Int,
    val hasNext: Boolean,
)

class RepositoryCandidate(
    val repository: GitHubRepository,
    // 관리자만 등록할 수 있다.
    val isAdmin: Boolean,
    // 이미 등록했으면 있다. 다른 workspace가 등록했으면 isTaken만 true다.
    val projectId: ProjectId?,
    val isTaken: Boolean = projectId != null,
)

// 등록의 결과. created가 false면 전에 등록한 프로젝트다.
class ProjectRegistration(
    val project: Project,
    val created: Boolean,
)

// 저장소의 파일을 읽어 만든 설정의 제안. 저장하지 않는다.
class SettingsSuggestion(
    val settings: ProjectSettings,
    // 왜 그렇게 제안했는지와 사람이 확인할 것.
    val notes: List<String>,
    // 제안한 환경의 내용. 저장하기 전에 무엇을 설치하고 어디에 연결하는지 보여 준다.
    val runtime: AgentRuntime,
)

// 프로젝트의 설정 화면에 필요한 것.
class ProjectSetup(
    val project: Project,
    val active: ProjectRevision?,
    // 마지막으로 저장한 설정. 활성화한 것과 같을 수 있다.
    val latest: ProjectRevision?,
    // latest를 마지막으로 확인한 것.
    val verification: ProjectVerification?,
    // 고를 수 있는 준비 방법과 그 내용.
    val profiles: Map<String, AgentRuntime>,
    // 준비 방법을 고르지 않았을 때의 환경.
    val defaultRuntime: AgentRuntime,
    // 고를 수 있는 에이전트의 이름.
    val taskAgents: List<String>,
    val analysisAgents: List<String>,
    // 병합 전 리뷰를 맡을 수 있는 것. 읽기만 하는 에이전트도 있다.
    val reviewAgents: List<String>,
)

// 저장할 수 없는 설정이다. reason을 사람에게 그대로 보여 준다.
class SettingsRejectedException(val reason: String) : RuntimeException(reason)

// 저장소의 관리자가 아니거나, 설치에서 그 저장소를 볼 수 없다.
class RepositoryNotRegistrableException : RuntimeException()

// 이 workspace에 연결한 설치가 아니거나, 로그인한 사람이 볼 수 없는 설치다. 둘을 구분해 주지 않는다.
class InstallationNotFoundException : RuntimeException()

// 다른 workspace가 이미 등록한 저장소다.
class RepositoryTakenException : RuntimeException()

// GitHub의 저장소를 읽어야 하는데 이 서버는 worker를 꺼 두었다(ade.worker.enabled=false). clone을 두는 곳과 GitHub에 연결하는 것이 없다.
class WorkerDisabledException : RuntimeException()
