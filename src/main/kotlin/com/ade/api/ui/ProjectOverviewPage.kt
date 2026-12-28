package com.ade.api.ui

import com.ade.domain.DefaultAgentProblem
import com.ade.domain.DefaultAgents
import com.ade.domain.GitHubSite
import com.ade.domain.GoalBoard
import com.ade.domain.InboxCounts
import com.ade.domain.Project
import com.ade.domain.ProjectOverview
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectSetup
import com.ade.domain.ProjectState
import com.ade.domain.RecheckScope
import com.ade.domain.StartPoint
import com.ade.domain.TaskStage
import com.ade.domain.Turn
import com.ade.domain.VerificationStatus
import com.ade.domain.WorkObstacle
import com.ade.domain.WorkReadiness

// 프로젝트의 첫 화면에 보여 줄 것. 사람이 다음에 할 일을 맨 위에 둔다.
class ProjectOverviewPage(
    val head: ProjectHead,
    // 지시를 적는 칸. 일을 맡는 프로젝트가 아니면 없다. 다만 적은 것이 거절됐으면 남긴다.
    val goalForm: GoalForm?,
    val goals: List<GoalRow>,
    // 끝난 것 몇 개.
    val endedGoals: List<GoalRow>,
    val steps: List<NextStep>,
    val pausable: Boolean,
    val cells: List<StageCell>,
    val tasks: ProjectTaskTable,
    val analyses: List<AnalysisRow>,
    // 사람이 정할 것이 남은 분석이 여기에 다 보이지 않는지.
    val hasMoreAnalyses: Boolean,
    val moreAnalysesHref: String,
    val settings: ProjectFacts?,
) {
    companion object {
        fun of(overview: ProjectOverview, setup: ProjectSetup, goals: GoalBoard, input: GoalInput, defaults: DefaultAgents, site: GitHubSite, times: Times): ProjectOverviewPage {
            val project: Project = overview.summary.project
            return ProjectOverviewPage(
                head = ProjectHead.of(project, ProjectSection.OVERVIEW, site),
                goalForm = if (project.state == ProjectState.READY || input.unsent) GoalForm.of(overview, goals, input) else null,
                goals = goals.ongoing.map { GoalRow.of(it, times) },
                endedGoals = goals.ended.map { GoalRow.of(it, times) },
                steps = stepsOf(overview, setup, defaults),
                pausable = project.state == ProjectState.READY,
                cells = ProjectCard.cellsOf(overview.summary),
                tasks = ProjectTaskTable(project.repository.name, overview.recentTasks.map { TaskRow.of(it, site, times) }),
                analyses = overview.undecided.map { AnalysisRow.of(it, times) },
                hasMoreAnalyses = overview.summary.undecided > overview.undecided.size,
                moreAnalysesHref = AnalysisListPage.href(undecidedOnly = true, project.id),
                settings = setup.active?.let {
                    ProjectFacts(it.number, it.settings.baseBranch, AgentFact.of(overview.tasks), AgentFact.of(overview.analyses), it.settings.checks.map { check -> CheckFact(check.command, placeOf(check)) })
                },
            )
        }

        private fun stepsOf(overview: ProjectOverview, setup: ProjectSetup, defaults: DefaultAgents): List<NextStep> {
            val project: Project = overview.summary.project
            val base = "/ui/projects/${project.id.value}"
            return when (project.state) {
                ProjectState.READY -> readySteps(overview, base) + newSettings(setup, defaults, base)
                ProjectState.PAUSED -> listOfNotNull(stateStep(setup)) + newSettings(setup, defaults, base)
                else -> listOfNotNull(stateStep(setup, overview.recheckScope))
            }
        }

        // 맡긴 일이 하나도 없을 때 할 일. 프로젝트의 목록에서도 쓴다.
        fun startOf(start: StartPoint): NextStep = with(start) {
            stateStep(setup)
                ?: tasks.obstacle?.let { NextStep(messageOf(it, project.state, "작업"), link = linkOf(it, project.state, project.id)) }
                ?: NextStep("끝나지 않은 작업이 없습니다.", "이슈를 골라 일을 맡깁니다.", issuesOf("/ui/projects/${project.id.value}"))
        }

        private fun issuesOf(base: String) = StepLink("이슈 보기", "$base/issues")

        // 일을 맡지 않는 프로젝트를 다시 맡게 하는 것. 맡고 있으면 없다.
        private fun stateStep(setup: ProjectSetup, recheckScope: RecheckScope? = null): NextStep? {
            val project: Project = setup.project
            val base = "/ui/projects/${project.id.value}"
            return when (project.state) {
                ProjectState.DRAFT -> draftStep(setup, "$base/settings")
                ProjectState.VERIFYING -> NextStep("검증이 도는지 확인하고 있습니다.", "통과하면 이슈를 맡길 수 있습니다. 라이브러리를 처음 받느라 몇 분 걸립니다.", link = StepLink("진행 상황 보기", "$base/settings#verification"))
                ProjectState.PAUSED -> pausedStep(setup, base)
                ProjectState.BLOCKED -> NextStep(
                    "저장소를 볼 권한을 잃어 멈췄습니다. ${project.blockedReason.orEmpty()}".trim(),
                    "GitHub에서 App의 설치와 저장소의 권한을 되돌린 뒤 다시 확인합니다. " + if (project.activeRevisionId == null) "되찾으면 설정을 이어서 합니다." else "되찾으면 일시 중지 상태가 되고, '다시 시작'을 눌러야 일을 맡습니다.",
                    StepLink("GitHub App 설정", INSTALLATION), StepButton("다시 확인", "$base/recheck"),
                    note = recheckScope?.let { RecheckNotice.describe(it) },
                )
                ProjectState.ARCHIVED -> NextStep("보관한 프로젝트입니다. 기록만 볼 수 있습니다.", "복원하면 설정을 다시 확인해야 일을 맡습니다.", button = StepButton("복원", "$base/restore"))
                ProjectState.READY -> null
            }
        }

        // 첫 설정을 저장하고, 확인하고, 일을 맡기기 시작하는 차례다.
        private fun draftStep(setup: ProjectSetup, settings: String): NextStep = when (setup.latest?.let { setup.verification?.status ?: VerificationStatus.CANCELED }) {
            null -> NextStep("아직 시작하지 않았습니다.", "저장소를 읽어 설정을 채워 줍니다. 보고 시작하면 됩니다.", StepLink("설정하기", settings))
            VerificationStatus.QUEUED, VerificationStatus.RUNNING -> NextStep("검증이 도는지 확인하고 있습니다.", "통과하면 이슈를 맡길 수 있습니다.", link = StepLink("진행 상황 보기", "$settings#verification"))
            VerificationStatus.SUCCEEDED -> NextStep("설정을 확인했습니다. 이제 일을 맡기기 시작할 수 있습니다.", link = StepLink("확인하고 시작", "$settings#verification"))
            VerificationStatus.FAILED -> NextStep("저장한 설정으로 검증이 통과하지 못했습니다.", link = StepLink("실패 이유 보기", "$settings#verification"))
            VerificationStatus.CANCELED, VerificationStatus.INTERRUPTED -> NextStep("설정을 저장했습니다. 검증이 통과하면 시작합니다.", link = StepLink("설정 계속하기", "$settings#verification"))
        }

        private fun readySteps(overview: ProjectOverview, base: String): List<NextStep> {
            val steps: MutableList<NextStep> = mutableListOf()
            val project: Project = overview.summary.project
            if (overview.tasks.obstacle != null) steps += NextStep(messageOf(overview.tasks.obstacle, project.state, "작업"), link = linkOf(overview.tasks.obstacle, project.state, project.id))
            else defaultProblemOf(overview.tasks)?.let { steps += NextStep(it, CHOOSE, StepLink("에이전트 선택", "$base/settings")) }
            val counts: InboxCounts = overview.counts
            fun count(turn: Turn): Int = counts.turns[turn] ?: 0
            if (count(Turn.ANSWER) > 0) {
                steps += NextStep("답을 기다리는 작업이 ${count(Turn.ANSWER)}개 있습니다.", "답하면 멈춘 일을 이어서 합니다.", StepLink("질문 보기", ProjectTasksPage.href(overview.summary.project.id.value, TaskStage.QUESTION)))
            }
            if (count(Turn.BROKEN) > 0) steps += NextStep("PR을 병합한 뒤 기준 브랜치의 CI가 실패했습니다.", "고치거나 병합한 것을 되돌려 주세요.", StepLink("할 일 보기", "/ui/inbox"))
            val reviews: Int = counts.reviews - count(Turn.BROKEN)
            if (reviews > 0) steps += NextStep("검토할 PR이 ${reviews}개 있습니다.", link = StepLink("PR 보기", "$base/pulls"))
            if (count(Turn.RETRY) > 0) {
                steps += NextStep("실패한 작업이 ${count(Turn.RETRY)}개 있습니다.", link = StepLink("실패한 작업 보기", ProjectTasksPage.href(overview.summary.project.id.value, TaskStage.FAILED)))
            }
            if (count(Turn.BLOCKS) > 0) steps += NextStep("뒤의 작업을 막고 있는 작업이 ${count(Turn.BLOCKS)}개 있습니다.", "다시 시도하거나 기다리는 작업을 취소합니다.", StepLink("할 일 보기", "/ui/inbox"))
            if (count(Turn.CONFIRM) > 0) steps += NextStep("바꿀 것이 없었는지 확인할 작업이 ${count(Turn.CONFIRM)}개 있습니다.", "확인해야 기다리는 작업이 시작합니다.", StepLink("할 일 보기", "/ui/inbox"))
            if (count(Turn.AGENT) > 0) steps += NextStep("맡을 에이전트가 없어 시작하지 못한 작업이 ${count(Turn.AGENT)}개 있습니다.", "어떤 에이전트가 필요한지 할 일에 적혀 있습니다.", StepLink("할 일 보기", "/ui/inbox"))
            if (overview.summary.undecided > 0) steps += NextStep("제안을 고르거나 질문에 답할 분석이 ${overview.summary.undecided}개 있습니다.", link = StepLink("분석 보기", "#undecided"))
            issueStep(overview, base)?.let { steps += it }
            return steps
        }

        // 지금 맡길 수 있는 것만 말한다. 분석은 쓰지 않아도 되는 기능이라, 할 수 없는 이유를 따로 한 줄로 두지 않고 여기의 설명에 적는다.
        private fun issueStep(overview: ProjectOverview, base: String): NextStep? {
            val obstacle: WorkObstacle? = overview.analyses.obstacle
            val issues: StepLink = issuesOf(base)
            if (obstacle != null) {
                val project: Project = overview.summary.project
                return if (overview.tasks.obstacle != null) null
                else NextStep("이슈를 골라 작업을 맡깁니다.", messageOf(obstacle, project.state, "분석"), issues, detailLink = linkOf(obstacle, project.state, project.id))
            }
            val problem: String? = defaultProblemOf(overview.analyses)
            return NextStep(
                if (overview.tasks.obstacle == null) "이슈를 골라 작업이나 분석을 맡깁니다." else "이슈를 골라 분석을 맡깁니다.",
                problem?.let { "$it $CHOOSE" }, issues, detailLink = problem?.let { StepLink("에이전트 선택", "$base/settings") },
            )
        }

        // 어느 설정으로 다시 시작하는지 버튼이 말한다. 화면을 연 뒤에 설정이 바뀌었으면 version이 달라 거절된다.
        private fun pausedStep(setup: ProjectSetup, base: String): NextStep {
            val hasVerified: Boolean = setup.latest?.id != setup.active?.id && setup.verification?.status == VerificationStatus.SUCCEEDED
            val used: String = setup.active?.let { "적용 중인 설정은 v${it.number}입니다. " }.orEmpty()
            return NextStep(
                "일을 멈춰 두었습니다.", "${used}멈춘 사이에 이슈에 쓴 댓글에는 다시 시작해도 움직이지 않습니다.",
                button = StepButton(setup.active?.let { "v${it.number}로 다시 시작" } ?: "다시 시작", "$base/resume", primary = !hasVerified),
            )
        }

        // 저장했지만 아직 쓰지 않는 설정. 확인을 통과했으면 여기서 바로 바꾼다.
        private fun newSettings(setup: ProjectSetup, defaults: DefaultAgents, base: String): List<NextStep> {
            val latest: ProjectRevision = setup.latest?.takeIf { it.id != setup.active?.id } ?: return emptyList()
            val active: ProjectRevision = setup.active ?: return emptyList()
            val state: ProjectState = setup.project.state
            val labels: List<String> = SettingsChange.between(active, latest, defaults.taskFor(setup.project.repository.name), defaults.analysis).map { it.label }.distinct()
            val changes: String = if (labels.isEmpty()) "달라진 것은 없습니다." else "달라진 것: ${labels.joinToString()}."
            val using: String = if (state == ProjectState.READY) "지금은 v${active.number} 설정으로 일합니다." else ""
            fun step(text: String, detail: String, link: String, button: StepButton? = null) = listOf(NextStep("새로 저장한 v${latest.number} 설정$text", "$detail $changes".trim(), StepLink(link, "$base/settings#verification"), button))
            return when (setup.verification?.status) {
                VerificationStatus.SUCCEEDED -> step("이 확인을 통과했지만 아직 쓰지 않습니다.", using, "바뀐 것 보기", StepButton(VerificationPlan.applyLabel(state, latest), "$base/activate", revisionId = latest.id.value))
                VerificationStatus.QUEUED, VerificationStatus.RUNNING ->
                    step("을 확인하고 있습니다.", if (state == ProjectState.READY && setup.verification.activateBy != null) "통과하면 바로 바꿉니다. 그때까지 v${active.number} 설정으로 일합니다."
                        else "통과해도 저절로 바꾸지 않습니다. $using".trim() +
                            // 멈추기 전에 "통과하면 적용"으로 맡긴 것이다.
                            if (setup.verification.activateBy != null) " 다만 그전에 v${active.number} 설정으로 다시 시작하면, 통과할 때 v${latest.number} 설정으로 바뀝니다." else "",
                        "진행 상황 보기")
                VerificationStatus.FAILED -> step("이 확인을 통과하지 못해 쓰지 않습니다.", using, "실패 이유 보기")
                VerificationStatus.CANCELED, VerificationStatus.INTERRUPTED, null -> step("은 확인하지 않아 쓰지 않습니다.", using, "바뀐 것 보기")
            }
        }

        private const val CHOOSE = "화면에서는 에이전트를 골라 맡길 수 있습니다."

        // App을 설치하거나 볼 수 있는 저장소를 바꾸러 GitHub로 가는 주소.
        const val INSTALLATION = "/ui/installations/new"
    }
}

// 사람이 다음에 할 일 하나.
class NextStep(
    val text: String,
    val detail: String? = null,
    val link: StepLink? = null,
    // 바로 상태를 바꾸는 버튼.
    val button: StepButton? = null,
    // 버튼을 누르면 어디까지 미치는지.
    val note: String? = null,
    // detail에 적은 것을 하러 가는 곳. link와 다를 때만 있다.
    val detailLink: StepLink? = null,
)

class StepLink(val label: String, val href: String)

class StepButton(
    val label: String,
    val action: String,
    // 바꿀 설정. 설정을 바꾸는 버튼에만 있다.
    val revisionId: String? = null,
    val primary: Boolean = true,
)

// 지금 따르는 설정.
class ProjectFacts(
    // 설정의 버전.
    val number: Int,
    val baseBranch: String,
    val agent: AgentFact,
    val analyst: AgentFact,
    val checks: List<CheckFact>,
)

// 고르지 않으면 맡을 에이전트.
class AgentFact(
    val name: String,
    // 어디에서 정했는지, 또는 맡을 수 없는 이유.
    val note: String?,
) {
    companion object {
        fun of(readiness: WorkReadiness): AgentFact = when (readiness.defaultProblem) {
            DefaultAgentProblem.NOT_CHOSEN -> if (readiness.agents.size == readiness.stuck.size) AgentFact("없음", null) else AgentFact("미설정", "이슈의 화면에서 골라 맡깁니다.")
            DefaultAgentProblem.NOT_REGISTERED -> AgentFact(checkNotNull(readiness.configured), "미등록")
            DefaultAgentProblem.READ_ONLY -> AgentFact(checkNotNull(readiness.configured), "읽기 전용")
            DefaultAgentProblem.NO_RESOURCE -> AgentFact(checkNotNull(readiness.configured), "자원 없음")
            DefaultAgentProblem.RESOURCE_OVER -> AgentFact(checkNotNull(readiness.configured), RESOURCE_OVER)
            null -> AgentFact(checkNotNull(readiness.configured), if (readiness.isServerDefault) "서버 기본값" else null)
        }
    }
}

class CheckFact(
    val command: String,
    // 실행할 곳.
    val place: String,
)

// 작업 현황의 표(tasks.html)에 넘길 것. 저장소의 이름이 있으면 줄마다 적지 않는다.
class ProjectTaskTable(
    val repo: String,
    val tasks: List<TaskRow>,
)
