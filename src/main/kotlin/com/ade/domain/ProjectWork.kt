package com.ade.domain

import java.time.Instant

// 프로젝트 하나에 맡긴 일의 수.
class ProjectSummary(
    val project: Project,
    // 하나도 없는 단계는 나오지 않는다.
    val counts: Map<TaskStage, Int>,
    // 아직 정하지 않은 제안이 있는 분석의 수. 답하지 않은 질문도 이 분석에 있다.
    val undecided: Int,
)

// 여러 프로젝트에서 끝나지 않은 일.
class OngoingWork(
    // 할 일은 묶음마다 오래 기다린 것부터 MAX_TODOS개까지, 다른 작업은 ADE가 하고 있는 것과 기다리는 것을 저마다 MAX_TASKS개까지다.
    val inbox: Inbox,
    // 할 일의 수를 모두 더하면 inbox의 수와 같다.
    val activities: Map<ProjectId, ProjectActivity>,
    // 할 일도 끝나지 않은 작업도 없을 때, 이어서 할 것이 있는 프로젝트. 모두 보관했으면 없다.
    val start: StartPoint?,
) {
    companion object {
        const val MAX_TODOS = 5
        const val MAX_TASKS = 10
    }
}

// 프로젝트 하나에서 지금 움직이는 것.
class ProjectActivity(
    val counts: InboxCounts,
    // 맡긴 일이 마지막으로 바뀐 때. 맡긴 일이 없으면 없다.
    val lastAt: Instant?,
    val autoMerge: AutoMergePolicy,
)

class StartPoint(
    val project: Project,
    val setup: ProjectSetup,
    val tasks: WorkReadiness,
)

// 사람이 정할 것이 남은 분석.
class UndecidedAnalysis(
    // 설정 파일에 적은 저장소의 것이면 없다.
    val projectId: ProjectId?,
    val entry: AnalysisEntry,
    // 이슈의 제목. 아직 읽지 않았거나 GitHub에 없으면 없다.
    val title: String?,
    val changedAt: Instant,
)

// 프로젝트의 첫 화면에 필요한 것.
class ProjectOverview(
    val summary: ProjectSummary,
    // 작업마다 누구 차례인지의 수.
    val counts: InboxCounts,
    val tasks: WorkReadiness,
    val analyses: WorkReadiness,
    // 마지막으로 바뀐 작업 몇 개.
    val recentTasks: List<TaskSummary>,
    // 사람이 정할 것이 남은 분석 몇 개.
    val undecided: List<AnalysisEntry>,
    // 막힌 프로젝트면 권한을 다시 확인할 때 함께 확인하는 것. 아니면 없다.
    val recheckScope: RecheckScope?,
)

// 화면에서 작업이나 분석을 맡길 수 있는지.
class WorkReadiness(
    val work: AgentWork,
    // 맡길 수 없으면 그 이유.
    val obstacle: WorkObstacle?,
    // 고를 수 있는 에이전트의 이름.
    val agents: List<String>,
    // 그 가운데 쓸 자원이 없거나 더 쓸 수 없어, 맡겨도 실행할 수 없는 것.
    val stuck: Set<String>,
    // 설정에 적은 기본 에이전트의 이름. 등록하지 않은 이름일 수도 있다.
    val configured: String?,
    // 그것을 프로젝트가 아니라 서버의 설정에서 가져왔는지.
    val isServerDefault: Boolean,
    // 등록했지만 코드를 고칠 도구가 없어 고를 수 없는 것. 작업일 때만 있다.
    private val readOnly: Set<String> = emptySet(),
    // stuck 가운데 자원은 있지만 모두 예산을 다 쓴 것.
    val over: Set<String> = emptySet(),
) {
    // 에이전트를 고르지 않았을 때 맡을 것. 정하지 않았거나 그 일을 맡을 수 없는 것이면 없다. 이슈의 댓글로 시킨 일도 이것이 맡는다.
    val defaultAgent: String? = configured?.takeIf { it in agents }

    // 화면에서는 에이전트를 골라 맡길 수 있어도, 이슈의 댓글로 시킨 일은 할 수 없는 이유. 할 수 있으면 없다.
    val defaultProblem: DefaultAgentProblem? = when {
        configured == null -> DefaultAgentProblem.NOT_CHOSEN
        configured in readOnly -> DefaultAgentProblem.READ_ONLY
        defaultAgent == null -> DefaultAgentProblem.NOT_REGISTERED
        defaultAgent in over -> DefaultAgentProblem.RESOURCE_OVER
        defaultAgent in stuck -> DefaultAgentProblem.NO_RESOURCE
        else -> null
    }
}

enum class WorkObstacle {
    // 프로젝트가 READY가 아니다.
    PROJECT_NOT_READY,
    // 그 일을 맡을 수 있는 에이전트를 하나도 등록하지 않았다.
    NO_AGENT,
    // 등록한 에이전트가 쓸 수 있는 자원이 하나도 없다.
    NO_RESOURCE,
    // 쓸 자원은 있지만 모두 예산을 다 썼다. 설정을 바꾸기 전에는 맡겨도 시작하지 않는다.
    RESOURCE_OVER,
}

enum class DefaultAgentProblem {
    // 프로젝트에도 서버에도 정하지 않았다.
    NOT_CHOSEN,
    // 정한 이름의 에이전트가 없거나, 다른 일을 맡는 것이다.
    NOT_REGISTERED,
    // 코드를 고칠 도구가 없어 작업을 맡지 못한다.
    READ_ONLY,
    NO_RESOURCE,
    RESOURCE_OVER,
}

// 이슈와 거기에 맡긴 일.
class IssueWork(
    val issue: ListedIssue,
    // 새로 맡긴 것부터다.
    val tasks: List<TaskSummary>,
    val analyses: List<AnalysisEntry>,
    // 새 작업을 맡기면 겹치는 것.
    val overlaps: List<WorkOverlap>,
)

class ProjectIssues(
    val project: Project,
    val issues: List<IssueWork>,
    val taskReadiness: WorkReadiness,
    // 0부터 센다.
    val page: Int,
    val hasNext: Boolean,
    // GitHub에서 읽지 못했으면 있고 issues는 비어 있다.
    val failure: IssuesUnreadableException?,
    // 등록하기로 했지만 아직 GitHub에 없는 이슈와, 얼마 전에 GitHub가 거절한 이슈. 새 것부터다.
    val unfiled: List<FiledIssue>,
)

// 이슈 하나와, 거기서 일을 맡기는 데 필요한 것.
class ProjectIssue(
    val project: Project,
    val number: Int,
    // GitHub에서 읽지 못했거나 그 번호의 이슈가 없으면 없다. 읽지 못한 것이면 failure가 있다.
    val issue: ListedIssue?,
    val failure: IssuesUnreadableException?,
    val tasks: List<TaskSummary>,
    val analyses: List<AnalysisEntry>,
    val taskReadiness: WorkReadiness,
    val analysisReadiness: WorkReadiness,
    // 새 작업을 맡기면 겹치는 것. 이슈 전체에 맡길 때의 것이라, 범위를 적으면 이보다 적을 수 있다.
    val overlaps: List<WorkOverlap>,
    // 먼저 끝나야 할 작업으로 고를 수 있는, 아직 끝나지 않은 작업. 기준 branch가 다른 것은 뺀다. 이 이슈의 것은 범위가 달라야 고를 수 있다.
    val priors: List<TaskSummary>,
    // 고친 것을 확인할 명령. 지금 활성화한 설정의 것이고, 활성화하지 않았으면 없다.
    val checks: List<Check>?,
)

// 프로젝트의 작업이나 PR의 목록 한 쪽.
class ProjectTasks(
    val summary: ProjectSummary,
    val stage: TaskStage?,
    val tasks: List<TaskSummary>,
    // 0부터 센다.
    val page: Int,
    val hasNext: Boolean,
) {
    companion object {
        const val PAGE_SIZE = 50
    }
}
